ALTER TABLE idempotency_keys DROP PRIMARY KEY, ADD PRIMARY KEY (user_id, idem_key);
