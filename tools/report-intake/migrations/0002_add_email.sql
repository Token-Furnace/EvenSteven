-- Optional contact address the person typed, or NULL when they gave none.
-- Not redacted and deleted with the row.
ALTER TABLE reports ADD COLUMN email TEXT;
