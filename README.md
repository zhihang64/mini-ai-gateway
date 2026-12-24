# Mini AI Gateway（轻量级 AI & MCP 统一治理网关）

参考 `Higress`（云原生 AI 网关）+ `LiteLLM`（多模型统一代理）+ `Langfuse`（全链路可观测）设计的精简 Java 21 工程，与 `workflow-engine` 联动，聚焦 **SSE 流式代理、Redis + Lua 双维度限流、多模型熔断降级、MCP 工具安全代理与 Kafka 异步观测**。

## 里程碑进度

- [x] **M0**：Spring Boot 3 骨架、Docker Compose（MySQL 8.4 / Redis 7 / Kafka 3.7 KRaft）、4 张核心表 `schema.sql`、可控故障注入 Mock LLM 服务与基础设施健康探针
- [x] **M1**：虚拟 Key 鉴权（Redis Cache-Aside + 空值防穿透 + 故障降级 MySQL）与 WebClient SSE 零缓冲流式透传（TTFT 统计 + 断连取消上游）
- [x] **M2**：多模型优先级+加权路由、环形数组滑动窗口熔断器（`CLOSED/OPEN/HALF_OPEN`）与首包前 SSE/同步自动 Fallback 降级
- [x] **M3**：Redis + Lua 分布式滑动窗口 QPS 限流 + 日 Token 预算预检/回扣（429 + `Retry-After` + Fail-Open 降级）
- [x] **M4**：MCP 工具安全代理（JSON-RPC 2.0 转发、租户工具白名单、DNS 级防 SSRF + 禁 302 重定向、Redis 会话级防 Agent 死循环）
- [x] **M5**：Kafka 异步观测批量落盘（手动 Ack + `trace_id` 唯一键幂等 + `rewriteBatchedStatements`）、租户聚合统计接口（P50/P95/P99/TTFT）与压测/百万行索引脚本
- [x] **v1.1**：零依赖实时演示与可观测控制台（启动后直接访问 `http://localhost:9080/`，支持现场演示 SSE 打字机、一键注入 429 故障、熔断器三态与 P95/P99 监控）
- [x] **v1.2**：Prometheus + Micrometer 四黄金指标（`/actuator/prometheus`）、虚拟 Key 签发与禁用主动删缓存 CRUD、通道热启停管理接口、多阶段 `Dockerfile`（ZGC）
- [x] **v1.3**：企业级 Prompt 安全护栏 & PII 可逆脱敏（Luhn 银行卡校验 + SSE 跨分片边界还原器）、租户隔离精确 Prompt 缓存 & 进程内 SingleFlight 并发请求合并、SSE 断流防白嫖 Token 估算与实时费用核算

## 快速启动

### 1. 启动本地基础设施

```powershell
docker compose up -d
docker ps
```

> 镜像已统一使用 `docker.m.daocloud.io/` 加速前缀；Kafka 采用 KRaft 单容器模式，无需 Zookeeper。

### 2. 运行测试与服务

```powershell
.\mvnw.cmd test
.\mvnw.cmd spring-boot:run
```

### 3. 本地默认测试凭据

- 虚拟 API Key：`sk-gw-dev-2026`（数据库仅存 SHA-256 哈希，租户 `dev-tenant`）
- 模型通道：`mock-primary`（priority=1）、`mock-backup`（priority=2）
- 预设 MCP 工具：`kb_search`

## M1 网关代理验证命令

```powershell
# 1. 无 Key 请求 -> 401 Unauthorized
curl.exe --noproxy "*" -i -X POST http://localhost:9080/v1/chat/completions `
  -H "Content-Type: application/json" `
  -d "{\"model\":\"deepseek-chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"

# 2. 合法 Key 非流式转发 -> 200（返回 X-Trace-Id / X-Gateway-Channel / X-Gateway-Latency-Ms）
curl.exe --noproxy "*" -i -X POST http://localhost:9080/v1/chat/completions `
  -H "Authorization: Bearer sk-gw-dev-2026" `
  -H "Content-Type: application/json" `
  -d "{\"model\":\"deepseek-chat\",\"messages\":[{\"role\":\"user\",\"content\":\"ping\"}],\"stream\":false}"

# 3. 合法 Key SSE 流式透传 -> 打字机逐 chunk 输出 + 服务端日志打印 TTFT
curl.exe --noproxy "*" -N -s -X POST http://localhost:9080/v1/chat/completions `
  -H "Authorization: Bearer sk-gw-dev-2026" `
  -H "Content-Type: application/json" `
  -d "{\"model\":\"deepseek-chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"stream\":true}"
```

## M0 验证命令

### 基础设施探针（MySQL / Redis / Kafka）

```powershell
Invoke-RestMethod http://localhost:9080/api/health/infra
```

### Mock LLM 非流式 & 流式调用

```powershell
# 非流式
Invoke-RestMethod -Method Post http://localhost:9080/mock/primary/v1/chat/completions `
  -ContentType "application/json" `
  -Body '{"model":"deepseek-chat","messages":[{"role":"user","content":"ping"}],"stream":false}'

# SSE 流式
curl.exe -N -s -X POST http://localhost:9080/mock/primary/v1/chat/completions `
  -H "Content-Type: application/json" `
  -d "{\"model\":\"deepseek-chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"stream\":true}"
```

### Mock LLM 运行时故障注入（M2 降级与 M5 压测专用）

```powershell
# 查看通道参数
Invoke-RestMethod http://localhost:9080/mock/admin/profiles

# 让 primary 强制返回 429
Invoke-RestMethod -Method Put http://localhost:9080/mock/admin/profiles/primary `
  -ContentType "application/json" `
  -Body '{"firstTokenDelayMs":40,"chunkIntervalMs":15,"forcedStatus":429,"errorRate":0.0}'

# 恢复 primary 正常
Invoke-RestMethod -Method Put http://localhost:9080/mock/admin/profiles/primary `
  -ContentType "application/json" `
  -Body '{"firstTokenDelayMs":40,"chunkIntervalMs":15,"forcedStatus":200,"errorRate":0.0}'
```
