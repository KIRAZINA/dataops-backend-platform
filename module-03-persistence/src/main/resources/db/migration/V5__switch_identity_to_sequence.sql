-- v1.1.0: switch persisted_record and outbox_event ID generation from
-- IDENTITY to SEQUENCE (allocationSize = 50) so Hibernate 6 can batch INSERTs
-- instead of paying one identity round-trip per row.
--
-- The legacy IDENTITY default on each id column is deliberately left in place:
-- dropping identity requires engine-specific syntax, Hibernate always supplies
-- an explicit id from the sequences below, and keeping the default preserves
-- compatibility with raw SQL inserts.
--
-- Sequence synchronization for pre-existing rows is performed right after this
-- migration by SequenceSyncFlywayCallback. Dynamic ALTER SEQUENCE ... RESTART
-- syntax with a subquery is H2-specific (PostgreSQL requires setval(...)), so
-- the callback computes MAX(id) through JDBC and uses the portable
-- ALTER SEQUENCE ... RESTART WITH <literal> form on both engines.
CREATE SEQUENCE IF NOT EXISTS persisted_record_seq START WITH 1 INCREMENT BY 50;
CREATE SEQUENCE IF NOT EXISTS outbox_event_seq START WITH 1 INCREMENT BY 50;
