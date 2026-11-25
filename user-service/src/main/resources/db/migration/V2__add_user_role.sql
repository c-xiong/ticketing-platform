-- One role per user. USER can register for events; ORGANIZER can also create them.
ALTER TABLE users
    ADD COLUMN role VARCHAR(20) NOT NULL DEFAULT 'USER'
        CHECK (role IN ('USER', 'ORGANIZER'));
