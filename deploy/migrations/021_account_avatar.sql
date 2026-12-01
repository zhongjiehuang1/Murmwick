CREATE TABLE IF NOT EXISTS murmwick_account_avatars (
 user_id BIGINT NOT NULL,
 owner_generation CHAR(36) NOT NULL,
 jpeg VARBINARY(10240) NOT NULL,
 PRIMARY KEY (user_id, owner_generation),
 CONSTRAINT murmwick_avatar_account_fk FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB;
