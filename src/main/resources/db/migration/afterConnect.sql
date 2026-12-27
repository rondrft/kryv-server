-- Runs in each connection that changes the tables: it is better to fail than to stop every request behind it.
SET lock_timeout = '10s';
