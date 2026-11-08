-- 웨딩 플랫폼(마이페이지) 기능을 위한 테이블
-- 적용 대상 DB: web (application-prod.yml / application-local.yml의 datasource)
-- 실행: mysql -u root -p web < wedding_platform_schema.sql

CREATE TABLE IF NOT EXISTS wedding_customer (
    idx            BIGINT        NOT NULL AUTO_INCREMENT,
    login_id       VARCHAR(50)   NOT NULL,
    password       VARCHAR(255)  NOT NULL,
    slug           VARCHAR(50)   NOT NULL,
    customer_name  VARCHAR(50)   NULL,
    phone          VARCHAR(20)   NULL,
    naver_order_no VARCHAR(50)   NULL,
    status         VARCHAR(20)   NOT NULL DEFAULT 'ACTIVE',
    invite_json    LONGTEXT      NULL,
    video_json     LONGTEXT      NULL,
    c_id           VARCHAR(50)   NULL,
    c_date         DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    u_id           VARCHAR(50)   NULL,
    u_date         DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    del_yn         CHAR(1)       NOT NULL DEFAULT 'N',
    PRIMARY KEY (idx),
    UNIQUE KEY uk_wedding_customer_login_id (login_id),
    UNIQUE KEY uk_wedding_customer_slug (slug)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS product_order (
    idx             BIGINT       NOT NULL AUTO_INCREMENT,
    customer_idx    BIGINT       NOT NULL,
    product_type    VARCHAR(20)  NOT NULL,   -- PAPER_INVITATION | MEAL_TICKET
    sample_code     VARCHAR(50)  NULL,
    quantity        INT          NOT NULL DEFAULT 1,
    recipient_name  VARCHAR(50)  NULL,
    recipient_phone VARCHAR(20)  NULL,
    shipping_addr   VARCHAR(255) NULL,
    memo            VARCHAR(500) NULL,
    status          VARCHAR(20)  NOT NULL DEFAULT 'REQUESTED', -- REQUESTED|CONFIRMED|ORDERED|SHIPPED|DONE|CANCELED
    c_id            VARCHAR(50)  NULL,
    c_date          DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    u_id            VARCHAR(50)  NULL,
    u_date          DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    del_yn          CHAR(1)      NOT NULL DEFAULT 'N',
    PRIMARY KEY (idx),
    KEY idx_product_order_customer_idx (customer_idx),
    CONSTRAINT fk_product_order_customer FOREIGN KEY (customer_idx) REFERENCES wedding_customer (idx)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
