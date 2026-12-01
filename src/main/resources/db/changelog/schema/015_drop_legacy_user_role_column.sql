-- users.user_role was the original column (see 001_init_schema.sql), but the User entity's `role` field never
-- mapped to it explicitly; Hibernate's ddl-auto:update created a second column named `role` instead, which is the
-- one every read/write in the app actually uses. user_role has been frozen at its default since, so it's dropped.
ALTER TABLE users DROP COLUMN IF EXISTS user_role;
