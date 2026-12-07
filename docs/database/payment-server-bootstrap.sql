-- Dev / Prod MySQL 초기 준비용.
-- 서버에서 관리자 계정으로 실행한다. Secrets의 DB_URL / DB_USERNAME / DB_PASSWORD와 맞춘다.
-- 비밀번호·호스트·계정명은 예시이므로 실제 Secrets 값으로 바꾼다.
-- 이미 스키마·계정이 있으면 다시 실행하지 않는다.
-- payment-current.sql 적용 전에 이 파일을 먼저 실행한다.

CREATE DATABASE IF NOT EXISTS payment
  DEFAULT CHARACTER SET utf8mb4
  DEFAULT COLLATE utf8mb4_unicode_ci;

-- Docker 컨테이너에서 원격 MySQL로 접속하므로 호스트는 '%' 또는 팀이 정한 대역을 쓴다.
-- 비밀번호는 GitHub Secrets(DB_PASSWORD_DEV / DB_PASSWORD_PROD)와 동일해야 한다.
CREATE USER IF NOT EXISTS 'payment_user'@'%' IDENTIFIED BY 'CHANGE_ME_TO_SECRET_PASSWORD';

GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES
  ON payment.* TO 'payment_user'@'%';

FLUSH PRIVILEGES;
