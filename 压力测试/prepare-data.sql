-- ============================================================
-- ShareShelf 压测数据准备脚本
-- 前置条件：
--   1. MySQL 8.0+，已对 shelf 库执行过 init.sql（建表）
--   2. 项目五个服务正常运行（本脚本可重复执行，重复数据自动跳过）
-- 生成内容：
--   - 600 个压测学生账号 PT1 ~ PT600（密码统一 123456）
--   - 1 个压测管理员 PTADMIN（密码 123456，用于调用预热接口）
--   - 20 个"热门池"ISBN（9787111000001~20，供 Redis 预热用）
--   - 20 个"非热门池"ISBN（9787222000001~20，走 DB 同步扣减路径）
--   - 每个 ISBN 1000 本可申领实体书（共 4 万本）
-- ============================================================

USE shelf;

-- ---------- 生成 1~1000 的辅助数字表 + 1~20 的 ISBN 序号表 ----------
-- 注意：MySQL 不允许同一条查询里引用两次临时表（Can't reopen table），
--       所以这里用两张独立的临时表做 CROSS JOIN
DROP TEMPORARY TABLE IF EXISTS tmp_nums;
DROP TEMPORARY TABLE IF EXISTS tmp_isbns;
CREATE TEMPORARY TABLE tmp_nums (n INT PRIMARY KEY);
INSERT IGNORE INTO tmp_nums (n)
SELECT t1.d * 100 + t2.d * 10 + t3.d + 1
FROM (SELECT 0 AS d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
      UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) t1
CROSS JOIN (SELECT 0 AS d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
      UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) t2
CROSS JOIN (SELECT 0 AS d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
      UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) t3;

CREATE TEMPORARY TABLE tmp_isbns (n INT PRIMARY KEY);
INSERT IGNORE INTO tmp_isbns (n)
SELECT n FROM tmp_nums WHERE n <= 20;

-- ---------- 1. 压测学生账号 600 个 ----------
-- 密码统一为 123456（BCrypt 已预生成，Spring Security BCryptPasswordEncoder 可直接校验）
INSERT IGNORE INTO sys_user (student_no, password, real_name, nickname, phone, role)
SELECT CONCAT('PT', n),
       '$2b$10$drG/2Eo1u6aI8xEs4WvDpOcT7IPNTH00C4g7pWRr4ybEU5136oBr6',
       CONCAT('压测用户', n), '', CONCAT('13800000', LPAD(n, 3, '0')), 0
FROM tmp_nums WHERE n <= 600;

-- ---------- 2. 压测管理员（调 /api/admin/book/preheat 用）----------
INSERT IGNORE INTO sys_user (student_no, password, real_name, nickname, phone, role)
VALUES ('PTADMIN', '$2b$10$drG/2Eo1u6aI8xEs4WvDpOcT7IPNTH00C4g7pWRr4ybEU5136oBr6',
        '压测管理员', '', '13899999999', 1);

-- ---------- 3. 初始化借阅额度表 ----------
INSERT IGNORE INTO user_borrow_quota (user_id, current_borrow_count, total_borrow_count, overdue_count)
SELECT id, 0, 0, 0 FROM sys_user
WHERE student_no = 'PTADMIN' OR (student_no REGEXP '^PT[0-9]+$' AND CAST(SUBSTRING(student_no, 3) AS UNSIGNED) <= 600);

-- ---------- 4. 热门池 ISBN × 20（会被预热到 Redis，走 MQ 异步路径）----------
INSERT IGNORE INTO book_sku (isbn, title, author, publisher, total_stock, available_stock)
SELECT CONCAT('978711100000', LPAD(n, 2, '0')), CONCAT('压测热门教材-', n),
       '压测作者', '压测出版社', 5000, 5000
FROM tmp_nums WHERE n <= 20;

-- ---------- 5. 非热门池 ISBN × 20（不预热，走 DB 乐观锁 + FIFO 同步路径）----------
INSERT IGNORE INTO book_sku (isbn, title, author, publisher, total_stock, available_stock)
SELECT CONCAT('978722200000', LPAD(n, 2, '0')), CONCAT('压测普通教材-', n),
       '压测作者', '压测出版社', 5000, 5000
FROM tmp_nums WHERE n <= 20;

-- ---------- 6. 实体书：热门池每个 ISBN 1000 本 ----------
INSERT IGNORE INTO book_instance (instance_code, isbn, status, location)
SELECT CONCAT('PTBH', LPAD(s.n, 4, '0'), '-', LPAD(k.n, 2, '0')),
       CONCAT('978711100000', LPAD(k.n, 2, '0')), 'AVAILABLE', '主书库'
FROM tmp_nums s CROSS JOIN tmp_isbns k
WHERE s.n <= 1000;

-- ---------- 7. 实体书：非热门池每个 ISBN 1000 本 ----------
INSERT IGNORE INTO book_instance (instance_code, isbn, status, location)
SELECT CONCAT('PTBN', LPAD(s.n, 4, '0'), '-', LPAD(k.n, 2, '0')),
       CONCAT('978722200000', LPAD(k.n, 2, '0')), 'AVAILABLE', '主书库'
FROM tmp_nums s CROSS JOIN tmp_isbns k
WHERE s.n <= 1000;

DROP TEMPORARY TABLE IF EXISTS tmp_nums;

-- ---------- 验证 ----------
SELECT '用户数(应为601)' AS item, COUNT(*) AS cnt FROM sys_user WHERE student_no LIKE 'PT%';
SELECT '热门池SKU(应为20)' AS item, COUNT(*) AS cnt FROM book_sku WHERE isbn LIKE '97871110000%';
SELECT '非热门池SKU(应为20)' AS item, COUNT(*) AS cnt FROM book_sku WHERE isbn LIKE '97872220000%';
SELECT '实体书(应为40000)' AS item, COUNT(*) AS cnt FROM book_instance WHERE instance_code LIKE 'PTB%';
