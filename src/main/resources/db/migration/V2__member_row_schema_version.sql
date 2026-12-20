-- Which Northstar export schema a stored row came from. Existing rows are all v1.
-- Lets the v2 reader be switched off (rows excluded on recompute) without deleting anything.
ALTER TABLE source_member_row ADD COLUMN schema_version VARCHAR(8) DEFAULT 'v1' NOT NULL;
