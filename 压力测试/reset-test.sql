-- ============================================================
-- ShareShelf 压测数据重置脚本（每轮压测结束后、下一轮压测前执行）
-- 只清理压测数据（PT 开头账号 / PTB 开头实体书 / 两个压测 ISBN 池），
-- 不影响真实业务数据。可重复执行。
-- 注意：执行完后热门池还需重跑 preheat-hot-stock.bat 同步 Redis 库存。
-- ============================================================

USE shelf;

-- 1. 清理压测用户产生的借阅记录
DELETE br FROM borrow_record br
JOIN sys_user u ON br.user_id = u.id
WHERE u.student_no REGEXP '^PT[0-9]+$' OR u.student_no = 'PTADMIN';

-- 2. 清空幂等操作日志（increaseBorrowCount/decreaseBorrowCount 的幂等凭证，
--    不清空的话新一轮压测的额度会被"幂等跳过"逻辑干扰）
--    注意：该表没有用户维度，会全量清空——仅建议在压测库执行
DELETE FROM idempotent_record;

-- 3. 重置压测用户借阅额度（每个用户重新可借 5 本）
UPDATE user_borrow_quota q
JOIN sys_user u ON q.user_id = u.id
SET q.current_borrow_count = 0, q.total_borrow_count = 0, q.overdue_count = 0
WHERE u.student_no REGEXP '^PT[0-9]+$' OR u.student_no = 'PTADMIN';

-- 4. 重置两个 ISBN 池的库存
UPDATE book_sku
SET total_stock = 5000, available_stock = 5000, version = 0
WHERE isbn LIKE '97871110000%' OR isbn LIKE '97872220000%';

-- 5. 释放所有被压测占用的实体书
UPDATE book_instance
SET status = 'AVAILABLE', reserved_by = 0, reserved_time = NULL
WHERE instance_code LIKE 'PTBH%' OR instance_code LIKE 'PTBN%';

-- 验证：以下查询应全部为 0 / 初始值
SELECT '剩余借阅记录(应为0)' AS item, COUNT(*) AS cnt FROM borrow_record br JOIN sys_user u ON br.user_id=u.id WHERE u.student_no LIKE 'PT%';
SELECT '负库存SKU(应为0)' AS item, COUNT(*) AS cnt FROM book_sku WHERE (isbn LIKE '97871110000%' OR isbn LIKE '97872220000%') AND available_stock < 0;
SELECT '占用实体书(应为0)' AS item, COUNT(*) AS cnt FROM book_instance WHERE (instance_code LIKE 'PTBH%' OR instance_code LIKE 'PTBN%') AND status <> 'AVAILABLE';
