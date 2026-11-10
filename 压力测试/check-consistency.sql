-- ============================================================
-- ShareShelf 压测观察点检查脚本（压测结束后执行）
-- 对应指南中的三大观察点：① 超卖 ② 数据一致性 ③ MQ 消费完成度
-- ============================================================

USE shelf;

-- ========== 观察点①：是否超卖 ==========
-- 有任何一行结果 = 发生超卖（正确实现应为 0 行）
SELECT '超卖检查(应为0行)' AS check_item, isbn, available_stock
FROM book_sku
WHERE (isbn LIKE '97871110000%' OR isbn LIKE '97872220000%')
  AND available_stock < 0;

-- 实体书被"超分配"检查：同一实体书不该被多条有效借阅记录占用
-- 有结果 = FIFO 分配或回滚有问题（应为 0 行）
SELECT '实体书重复占用检查(应为0行)' AS check_item, instance_id, COUNT(*) AS cnt
FROM borrow_record
WHERE status IN ('PENDING_PICKUP', 'BORROWED', 'OVERDUE')
GROUP BY instance_id
HAVING cnt > 1;

-- ========== 观察点②：Redis 与 DB 库存一致性（热门池）==========
-- 期望：5000 - 已分配实例数 = available_stock（刚压完可能差几本 = MQ 还在消化，等1分钟再看）
SELECT s.isbn, s.available_stock AS db可用库存,
       (SELECT COUNT(*) FROM book_instance i
        WHERE i.isbn = s.isbn AND i.status IN ('RESERVED','BORROWED')) AS 已分配实例数,
       5000 - (SELECT COUNT(*) FROM book_instance i
        WHERE i.isbn = s.isbn AND i.status IN ('RESERVED','BORROWED')) AS 期望的db库存
FROM book_sku s
WHERE s.isbn LIKE '97871110000%'
ORDER BY s.isbn;
-- Redis 侧对照（在 Redis 所在机器执行）：GET stock:9787111000001
-- 期望：Redis 值 = 5000 - 成功申领数（与"期望的db库存"一致）

-- ========== 观察点③：MQ 消费完成度 / 幂等正确性 ==========
-- 借阅记录数 vs 占用实体书数：两者应相等（相差=MQ 还在消费；差很多=丢消息或补偿异常）
SELECT
  (SELECT COUNT(*) FROM borrow_record br JOIN sys_user u ON br.user_id=u.id
   WHERE u.student_no REGEXP '^PT[0-9]+$') AS 压测借阅记录数,
  (SELECT COUNT(*) FROM book_instance
   WHERE (instance_code LIKE 'PTBH%' OR instance_code LIKE 'PTBN%')
     AND status IN ('RESERVED','BORROWED')) AS 占用实体书数;

-- 成功申领的用户额度核对：PT 用户 current_borrow_count 总和应 = 借阅记录数
-- （不等 = 占用额度与实际记录不一致，幂等/回滚有缺陷）
SELECT
  (SELECT IFNULL(SUM(q.current_borrow_count),0) FROM user_borrow_quota q
   JOIN sys_user u ON q.user_id=u.id
   WHERE u.student_no REGEXP '^PT[0-9]+$' AND u.current_borrow_count > 0) AS 额度占用总和,
  (SELECT COUNT(*) FROM borrow_record br JOIN sys_user u ON br.user_id=u.id
   WHERE u.student_no REGEXP '^PT[0-9]+$'
     AND br.status IN ('PENDING_PICKUP','BORROWED','OVERDUE')) AS 有效借阅记录数;

-- ========== 附加：死信监控（消费失败会落这里，理想为 0 行新增）==========
SELECT type, status, error_msg, create_time
FROM dead_letter_record
ORDER BY create_time DESC
LIMIT 20;
