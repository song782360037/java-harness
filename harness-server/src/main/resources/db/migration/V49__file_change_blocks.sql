ALTER TABLE harness_file_change ADD COLUMN proposed_content CLOB;
ALTER TABLE harness_file_change ADD COLUMN block_states VARCHAR(2500) NOT NULL DEFAULT '';
