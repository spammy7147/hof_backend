CREATE INDEX idx_battle_logs_account_outcome_created
    ON battle_logs (account_id, outcome, created_at DESC, id DESC);
