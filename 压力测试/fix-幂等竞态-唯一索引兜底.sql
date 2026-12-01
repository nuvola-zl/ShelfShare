-- ============================================================
-- 修复：同秒并发重复申领的幂等竞态（压测发现 0.08%）
--
-- 根因：热门路径是「同步校验 + 异步落库」。
--       两条同用户同 ISBN 的并发请求在彼此落库前都通过了同步段的
--       "是否已借" 校验，随后各自生成不同 recordNo 落库成功。
--       requestId 唯一索引挡不住——因为两次请求 requestId 本来就不同。
--
-- 方案：只对「有效状态」记录加 (user_id, isbn) 唯一约束。
--       用 MySQL 生成列：有效状态拼出 user_id:isbn，无效状态(RETURNED/
--       CANCELLED) 置 NULL；MySQL 唯一索引允许多个 NULL，
--       因此归还后仍可再次申领同一 ISBN，业务语义不变。
--
-- 兼容：MySQL 5.7+ 生成列语法；8.0 亦可用。
-- 执行前请务必先跑第 0 步查重；有重复数据先人工清理再继续。
-- ============================================================

-- ⚠️ 重要：ShareShelf 的数据库名是 shelf，不是 leaseguardian。
--    如果你连的是 leaseguardian（租赁项目），会报 1146 Table doesn't exist。
--    下面这行先切到正确的库；如果你用了别的库名，把它改成你的实际库名。
USE shelf;

-- ---------- 第 0 步：查重（必须先跑，确认结果为 0 行） ----------
-- 已存在的"同用户同 ISBN 且处于有效状态"的重复记录：
SELECT user_id, isbn, COUNT(*) AS cnt,
       GROUP_CONCAT(record_no ORDER BY create_time) AS record_nos
FROM borrow_record
WHERE status IN ('PENDING_PICKUP', 'BORROWED', 'OVERDUE')
GROUP BY user_id, isbn
HAVING COUNT(*) > 1;

-- 若无重复，继续；若有，先人工核对并取消/合并多余记录，例如：
-- UPDATE borrow_record SET status='CANCELLED', cancel_reason='DUPLICATE_CLEANUP'
-- WHERE record_no IN ('这里填多余的凭证号');

-- ---------- 第 1 步：加生成列 + 唯一索引 ----------
ALTER TABLE borrow_record
    ADD COLUMN active_user_isbn VARCHAR(48)
        GENERATED ALWAYS AS (
            CASE
                WHEN status IN ('PENDING_PICKUP', 'BORROWED', 'OVERDUE')
                    THEN CONCAT(user_id, ':', isbn)
                ELSE NULL
            END
        ) STORED
        COMMENT '有效借阅的 用户:ISBN 组合，供唯一索引防并发重复申领',
    ADD UNIQUE KEY uk_active_user_isbn (active_user_isbn)
        COMMENT '同一用户同一ISBN同时只能有一条有效借阅记录';

-- ---------- 第 2 步：验证索引已生效 ----------
SHOW INDEX FROM borrow_record WHERE Key_name = 'uk_active_user_isbn';

-- ---------- 第 3 步：回归验证（可选，在测试库执行） ----------
-- 插入第一条有效记录应成功；
-- INSERT INTO borrow_record
--   (record_no, request_id, user_id, instance_id, isbn, pickup_deadline, status)
-- VALUES ('TEST-DUP-001','REQ-DUP-001', 999999, 888888, '978-7-111-00000-0', NOW(), 'PENDING_PICKUP');
--
-- 再插第二条同 user+isbn 的有效记录应报 1062 Duplicate entry —— 证明竞态被兜住：
-- INSERT INTO borrow_record
--   (record_no, request_id, user_id, instance_id, isbn, pickup_deadline, status)
-- VALUES ('TEST-DUP-002','REQ-DUP-002', 999999, 888889, '978-7-111-00000-0', NOW(), 'PENDING_PICKUP');
--
-- 归还第一条后，再次申领应成功（NULL 不参与唯一约束）：
-- UPDATE borrow_record SET status='RETURNED' WHERE record_no='TEST-DUP-001';
-- INSERT INTO borrow_record
--   (record_no, request_id, user_id, instance_id, isbn, pickup_deadline, status)
-- VALUES ('TEST-DUP-003','REQ-DUP-003', 999999, 888890, '978-7-111-00000-0', NOW(), 'PENDING_PICKUP');
--
-- 清理测试数据：
-- DELETE FROM borrow_record WHERE record_no LIKE 'TEST-DUP-%';

-- ============================================================
-- 配套代码改动（本次已落地，需重新部署 borrow 服务）：
-- BorrowApplyConsumer 落库处捕获 DuplicateKeyException，
-- 命中唯一索引时视为幂等成功：删 pending + ACK，不再重复扣库存/额度。
-- 这样即使并发穿透了同步校验，DB 唯一索引也能兜住，且不会进死信。
-- ============================================================
