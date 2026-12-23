-- 追踪每个 URL 的真实连续失败次数，供 scan_security 指数退避使用。
-- 修复此前按 dependency_asset_evidence 行数统计（实为关联指纹数）导致的退避语义错误。
CREATE TABLE IF NOT EXISTS url_fetch_state (
    effective_url TEXT NOT NULL,
    asset_type TEXT NOT NULL,
    consecutive_fails INT NOT NULL DEFAULT 0,
    last_status TEXT NOT NULL DEFAULT 'pending',
    last_error TEXT,
    last_attempt_at TEXT,
    PRIMARY KEY (effective_url, asset_type)
);

CREATE INDEX IF NOT EXISTS idx_url_fetch_state_attempt
    ON url_fetch_state(asset_type, last_attempt_at);
