SET NAMES utf8mb4;
CREATE DATABASE IF NOT EXISTS ai_gateway DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE ai_gateway;

-- 1. 租户虚拟 Key 与配额表
CREATE TABLE IF NOT EXISTS api_keys (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    tenant_name VARCHAR(64) NOT NULL,
    key_prefix VARCHAR(24) NOT NULL,
    key_hash CHAR(64) NOT NULL COMMENT 'SHA-256 hex digest, never store plaintext',
    qps_limit INT NOT NULL DEFAULT 20,
    daily_token_limit BIGINT NOT NULL DEFAULT 1000000,
    allowed_models JSON NOT NULL,
    allowed_mcp_tools JSON NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_key_hash (key_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 2. 上游模型通道配置表
CREATE TABLE IF NOT EXISTS model_channels (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    channel_name VARCHAR(64) NOT NULL,
    provider VARCHAR(32) NOT NULL,
    model_name VARCHAR(64) NOT NULL,
    base_url VARCHAR(255) NOT NULL,
    api_key_encrypted VARCHAR(255) NOT NULL,
    priority INT NOT NULL DEFAULT 1 COMMENT 'Lower value has higher priority',
    weight INT NOT NULL DEFAULT 100,
    timeout_ms INT NOT NULL DEFAULT 5000,
    status VARCHAR(16) NOT NULL DEFAULT 'ENABLED',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_channel_name (channel_name),
    KEY idx_model_priority (model_name, status, priority)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 3. 下游 MCP 工具服务注册表
CREATE TABLE IF NOT EXISTS mcp_servers (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    server_name VARCHAR(64) NOT NULL,
    tool_name VARCHAR(64) NOT NULL,
    endpoint_url VARCHAR(255) NOT NULL,
    transport_type VARCHAR(16) NOT NULL DEFAULT 'HTTP',
    max_calls_per_session INT NOT NULL DEFAULT 10,
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_tool_name (tool_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 4. 全链路观测与计费日志表
CREATE TABLE IF NOT EXISTS gateway_traces (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    trace_id VARCHAR(64) NOT NULL,
    api_key_id BIGINT NOT NULL,
    request_type VARCHAR(16) NOT NULL COMMENT 'CHAT / MCP',
    channel_id BIGINT NULL,
    model_name VARCHAR(64) NULL,
    ttft_ms INT NULL,
    total_latency_ms INT NOT NULL,
    prompt_tokens INT NOT NULL DEFAULT 0,
    completion_tokens INT NOT NULL DEFAULT 0,
    http_status INT NOT NULL,
    fallback_used TINYINT(1) NOT NULL DEFAULT 0,
    error_msg VARCHAR(512) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_key_created (api_key_id, created_at),
    UNIQUE KEY uk_trace_id (trace_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Seed data (idempotent)
INSERT IGNORE INTO api_keys (
    tenant_name, key_prefix, key_hash, qps_limit, daily_token_limit, allowed_models, allowed_mcp_tools, status
) VALUES (
    'dev-tenant',
    'sk-gw-dev',
    SHA2('sk-gw-dev-2026', 256),
    20,
    1000000,
    JSON_ARRAY('gpt-4o-mini', 'deepseek-chat'),
    JSON_ARRAY('kb_search', 'http_fetch'),
    'ACTIVE'
);

INSERT IGNORE INTO model_channels (
    channel_name, provider, model_name, base_url, api_key_encrypted, priority, weight, timeout_ms, status
) VALUES
(
    'mock-primary',
    'MOCK',
    'deepseek-chat',
    'http://localhost:9080/mock/primary/v1',
    'mock-key-primary',
    1,
    100,
    3000,
    'ENABLED'
),
(
    'mock-backup',
    'MOCK',
    'deepseek-chat',
    'http://localhost:9080/mock/backup/v1',
    'mock-key-backup',
    2,
    100,
    3000,
    'ENABLED'
);

INSERT IGNORE INTO mcp_servers (
    server_name, tool_name, endpoint_url, transport_type, max_calls_per_session, enabled
) VALUES (
    'ai-knowledge-base',
    'kb_search',
    'http://localhost:8000/mcp/kb_search',
    'HTTP',
    5,
    1
);
