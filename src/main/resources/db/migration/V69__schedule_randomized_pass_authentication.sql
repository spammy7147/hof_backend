ALTER TABLE captcha_pass_maintenance ADD COLUMN authentication_basis_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE captcha_pass_maintenance ADD COLUMN next_authentication_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE captcha_pass_maintenance ADD COLUMN last_answered_challenge_id BIGINT;
