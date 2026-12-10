CREATE TABLE server_settings (
    singleton    boolean PRIMARY KEY CHECK (singleton),
    server_epoch uuid    NOT NULL
);

INSERT INTO server_settings (singleton, server_epoch) VALUES (true, gen_random_uuid());
