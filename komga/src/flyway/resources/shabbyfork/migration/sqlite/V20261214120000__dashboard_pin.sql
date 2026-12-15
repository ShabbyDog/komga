CREATE TABLE DASHBOARD_PIN
(
    USER_ID   varchar  NOT NULL,
    KIND      varchar  NOT NULL, -- 'SERIES' or 'READLIST'
    TARGET_ID varchar  NOT NULL, -- series id (SERIES) or read list id (READLIST)
    PINNED_AT datetime NOT NULL,
    PRIMARY KEY (USER_ID, KIND, TARGET_ID)
);
CREATE INDEX idx__dashboard_pin__user_kind ON DASHBOARD_PIN (USER_ID, KIND);
