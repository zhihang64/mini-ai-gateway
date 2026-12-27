-- 100 万行 gateway_traces 压测造数与 EXPLAIN ANALYZE 索引对比脚本
-- 用法：docker exec -i ai-gateway-mysql mysql -uroot -proot1234 ai_gateway < sql/perf-seed-1m.sql
SET NAMES utf8mb4;
USE ai_gateway;

-- 1. 利用 MySQL 8 递归 CTE 构造 1000 行种子表，交叉连接 1000 次快速生成 100 万行（约 15-30 秒）
SET SESSION cte_max_recursion_depth = 2000;

DROP TEMPORARY TABLE IF EXISTS tmp_seq_a;
DROP TEMPORARY TABLE IF EXISTS tmp_seq_b;
CREATE TEMPORARY TABLE tmp_seq_a (n INT PRIMARY KEY);
CREATE TEMPORARY TABLE tmp_seq_b (n INT PRIMARY KEY);
INSERT INTO tmp_seq_a (n)
WITH RECURSIVE seq AS (
    SELECT 1 AS n
    UNION ALL
    SELECT n + 1 FROM seq WHERE n < 1000
)
SELECT n FROM seq;
INSERT INTO tmp_seq_b (n) SELECT n FROM tmp_seq_a;

INSERT IGNORE INTO gateway_traces (
    trace_id, api_key_id, request_type, channel_id, model_name,
    ttft_ms, total_latency_ms, prompt_tokens, completion_tokens,
    http_status, fallback_used, created_at
)
SELECT
    CONCAT('perf-', a.n, '-', b.n),
    1 + ((a.n + b.n) % 20),
    'CHAT',
    1 + (b.n % 2),
    'deepseek-chat',
    30 + (b.n % 120),
    80 + (b.n % 400),
    100 + (b.n % 500),
    50 + (a.n % 300),
    200,
    IF(b.n % 20 = 0, 1, 0),
    DATE_SUB(NOW(), INTERVAL ((a.n * 1000 + b.n) % 864000) SECOND)
FROM tmp_seq_a a
CROSS JOIN tmp_seq_b b;

ANALYZE TABLE gateway_traces;

-- 2. 对比实验（建议手动分两步执行记录 EXPLAIN ANALYZE 实际耗时）：
-- [优化前] 临时删掉联合索引：ALTER TABLE gateway_traces DROP INDEX idx_key_created;
-- EXPLAIN ANALYZE
-- SELECT id, trace_id, total_latency_ms, created_at
-- FROM gateway_traces
-- WHERE api_key_id = 1
-- ORDER BY created_at DESC
-- LIMIT 20;
--
-- [优化后] 重建联合索引：ALTER TABLE gateway_traces ADD INDEX idx_key_created (api_key_id, created_at);
-- ANALYZE TABLE gateway_traces;
-- 再次执行上面的 EXPLAIN ANALYZE，观察全表扫 (Table scan + Sort) -> 反向索引扫描 (Backward index scan, 仅扫 20 行)！
