package com.shelf.borrow.service.impl;

import com.shelf.api.dto.donate.BookInstanceDTO;
import com.shelf.api.dto.donate.DeductStockRequest;
import com.shelf.api.dto.donate.ReleaseStockRequest;
import com.shelf.api.dto.user.UserStatusDTO;
import com.shelf.api.feign.donate.DonateFeignApi;
import com.shelf.api.feign.user.UserFeignApi;
import com.shelf.borrow.domain.dto.ApplyDTO;
import com.shelf.borrow.entity.BorrowRecord;
import com.shelf.borrow.mapper.BorrowRecordMapper;
import com.shelf.common.code.ErrorCode;
import com.shelf.common.context.UserContext;
import com.shelf.common.exception.BusinessException;
import com.shelf.common.result.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 申领核心逻辑单元测试。
 * 纯 Mockito，不启动 Spring 容器、不连 MySQL/Redis/MQ/Nacos。
 * 覆盖：登录校验、分布式锁、幂等、冻结/额度校验、热门/非热门双路径、补偿回滚。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BorrowServiceImplTest {

    @Mock private UserFeignApi userFeignApi;
    @Mock private DonateFeignApi donateFeignApi;
    @Mock private StringRedisTemplate redisTemplate;
    @Mock private RedissonClient redissonClient;
    @Mock private RabbitTemplate rabbitTemplate;
    @Mock private BorrowRecordMapper baseMapper;
    @Mock private com.shelf.borrow.mapper.BookInstanceMapper bookInstanceMapper;
    @Mock private com.shelf.borrow.mapper.DeadLetterRecordMapper deadLetterRecordMapper;

    @Mock private RLock lock;
    @Mock private ValueOperations<String, String> valueOperations;

    @InjectMocks private BorrowServiceImpl service;

    private ApplyDTO dto;

    @BeforeEach
    void setUp() throws Exception {
        // MyBatis-Plus 的 baseMapper 是父类字段，构造器注入不会带上，手动塞进去
        ReflectionTestUtils.setField(service, "baseMapper", baseMapper);

        // 默认：已登录、能拿到锁、Redis 字符串操作可用
        UserContext.setUserId(1001L);
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        dto = new ApplyDTO();
        dto.setRequestId("REQ-20260821-0001");
        dto.setIsbn("978-7-111-54493-7");
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    private UserStatusDTO normalUser(int borrowCount) {
        UserStatusDTO u = new UserStatusDTO();
        u.setUserId(1001L);
        u.setFrozen(false);
        u.setCurrentBorrowCount(borrowCount);
        return u;
    }

    // ============ 前置校验 ============

    @Test
    @DisplayName("未登录申领 → 抛未授权")
    void apply_whenNotLogin_shouldThrowUnauthorized() {
        UserContext.clear();

        BusinessException ex = assertThrows(BusinessException.class, () -> service.apply(dto));
        assertEquals(ErrorCode.UNAUTHORIZED, ex.getCode());
        verifyNoInteractions(userFeignApi, donateFeignApi, rabbitTemplate);
    }

    @Test
    @DisplayName("没抢到分布式锁 → 抛系统错误，不查用户不扣库存")
    void apply_whenLockFailed_shouldThrowSystemError() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.apply(dto));
        assertEquals(ErrorCode.SYSTEM_ERROR, ex.getCode());
        assertTrue(ex.getMessage().contains("操作太频繁"));
        verifyNoInteractions(userFeignApi, donateFeignApi);
    }

    @Test
    @DisplayName("幂等命中：同 requestId 已存在 → 直接返回旧记录，不重复扣库存")
    void apply_whenRequestIdExists_shouldReturnExisting() {
        BorrowRecord exist = new BorrowRecord();
        exist.setRequestId(dto.getRequestId());
        exist.setRecordNo("BR20260821-000001");
        exist.setStatus("PENDING_PICKUP");
        when(baseMapper.selectOne(any())).thenReturn(exist);

        var vo = service.apply(dto);

        assertEquals("BR20260821-000001", vo.getRecordNo());
        assertEquals("PENDING_PICKUP", vo.getStatus());
        verifyNoInteractions(userFeignApi, donateFeignApi, rabbitTemplate);
    }

    @Test
    @DisplayName("账号被冻结 → 禁止申领")
    void apply_whenUserFrozen_shouldThrowForbidden() {
        UserStatusDTO frozen = normalUser(0);
        frozen.setFrozen(true);
        when(userFeignApi.getUserStatus(1001L)).thenReturn(Result.success(frozen));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.apply(dto));
        assertEquals(ErrorCode.FORBIDDEN, ex.getCode());
        assertTrue(ex.getMessage().contains("冻结"));
    }

    @Test
    @DisplayName("借阅数已达上限(5) → 禁止申领")
    void apply_whenBorrowLimitReached_shouldThrowForbidden() {
        when(userFeignApi.getUserStatus(1001L)).thenReturn(Result.success(normalUser(5)));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.apply(dto));
        assertEquals(ErrorCode.FORBIDDEN, ex.getCode());
        assertTrue(ex.getMessage().contains("上限"));
    }

    @Test
    @DisplayName("已借同一 ISBN 未归还 → 禁止重复申领")
    void apply_whenAlreadyBorrowedSameIsbn_shouldThrowParamError() {
        when(userFeignApi.getUserStatus(1001L)).thenReturn(Result.success(normalUser(1)));
        when(baseMapper.selectCount(any())).thenReturn(1L);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.apply(dto));
        assertEquals(ErrorCode.PARAM_ERROR, ex.getCode());
        assertTrue(ex.getMessage().contains("已借阅"));
    }

    // ============ 热门路径：Redis 预扣 + MQ ============

    @Test
    @DisplayName("热门教材申领成功 → 预扣库存、发 MQ、返回 PROCESSING")
    void apply_hotPath_success_shouldReturnProcessing() {
        when(userFeignApi.getUserStatus(1001L)).thenReturn(Result.success(normalUser(0)));
        when(baseMapper.selectCount(any())).thenReturn(0L);
        when(redisTemplate.hasKey("stock:" + dto.getIsbn())).thenReturn(true);
        when(userFeignApi.increaseBorrowCount(1001L, dto.getRequestId())).thenReturn(Result.success());
        when(valueOperations.decrement("stock:" + dto.getIsbn())).thenReturn(9L);
        when(valueOperations.increment(anyString())).thenReturn(1L); // 生成凭证号

        var vo = service.apply(dto);

        assertEquals("PROCESSING", vo.getStatus());
        assertEquals(dto.getIsbn(), vo.getIsbn());
        assertNotNull(vo.getRecordNo());
        verify(rabbitTemplate).convertAndSend(anyString(), anyString(), any(Object.class));
        verify(valueOperations).set(anyString(), anyString(), eq(1L), eq(TimeUnit.DAYS));
    }

    @Test
    @DisplayName("热门教材库存被抢完 → 回滚 Redis 库存与用户额度，抛库存不足")
    void apply_hotPath_stockInsufficient_shouldRollback() {
        when(userFeignApi.getUserStatus(1001L)).thenReturn(Result.success(normalUser(0)));
        when(baseMapper.selectCount(any())).thenReturn(0L);
        when(redisTemplate.hasKey("stock:" + dto.getIsbn())).thenReturn(true);
        when(userFeignApi.increaseBorrowCount(1001L, dto.getRequestId())).thenReturn(Result.success());
        when(valueOperations.decrement("stock:" + dto.getIsbn())).thenReturn(-1L);
        when(userFeignApi.decreaseBorrowCount(1001L, dto.getRequestId())).thenReturn(Result.success());

        BusinessException ex = assertThrows(BusinessException.class, () -> service.apply(dto));
        assertEquals(ErrorCode.PARAM_ERROR, ex.getCode());
        assertTrue(ex.getMessage().contains("库存不足"));
        // 关键：预扣成负数后必须 +1 回滚，且额度要释放
        verify(valueOperations).increment("stock:" + dto.getIsbn());
        verify(userFeignApi).decreaseBorrowCount(1001L, dto.getRequestId());
        verifyNoInteractions(rabbitTemplate); // 没库存就不该发 MQ
    }

    // ============ 非热门路径：同步扣 DB ============

    @Test
    @DisplayName("非热门教材申领成功 → 同步扣库存、生成借阅记录、返回 PENDING_PICKUP")
    void apply_normalPath_success_shouldReturnPendingPickup() {
        BookInstanceDTO instance = new BookInstanceDTO();
        instance.setInstanceId(88L);
        instance.setInstanceCode("BK-00088");
        instance.setTitle("Java 程序设计");
        instance.setLocation("A 区 3 架");

        when(userFeignApi.getUserStatus(1001L)).thenReturn(Result.success(normalUser(0)));
        when(baseMapper.selectCount(any())).thenReturn(0L);
        when(redisTemplate.hasKey("stock:" + dto.getIsbn())).thenReturn(false);
        when(donateFeignApi.deductStock(any(DeductStockRequest.class)))
                .thenReturn(Result.success(instance));
        when(userFeignApi.increaseBorrowCount(1001L, dto.getRequestId())).thenReturn(Result.success());
        when(valueOperations.increment(anyString())).thenReturn(2L);

        var vo = service.apply(dto);

        assertEquals("PENDING_PICKUP", vo.getStatus());
        assertEquals("Java 程序设计", vo.getBookTitle());
        assertEquals("BK-00088", vo.getInstanceCode());
        verify(baseMapper).insert(any(BorrowRecord.class));
        verify(userFeignApi).increaseBorrowCount(1001L, dto.getRequestId());
        verifyNoInteractions(rabbitTemplate); // 非热门不走 MQ
    }

    @Test
    @DisplayName("非热门教材：额度占用失败 → 释放已扣的 DB 库存并抛异常")
    void apply_normalPath_quotaFailed_shouldReleaseStock() {
        BookInstanceDTO instance = new BookInstanceDTO();
        instance.setInstanceId(88L);
        instance.setTitle("Java 程序设计");

        when(userFeignApi.getUserStatus(1001L)).thenReturn(Result.success(normalUser(0)));
        when(baseMapper.selectCount(any())).thenReturn(0L);
        when(redisTemplate.hasKey("stock:" + dto.getIsbn())).thenReturn(false);
        when(donateFeignApi.deductStock(any(DeductStockRequest.class)))
                .thenReturn(Result.success(instance));
        when(userFeignApi.increaseBorrowCount(1001L, dto.getRequestId()))
                .thenReturn(Result.error(ErrorCode.BORROW_LIMIT_EXCEEDED, "额度已满"));
        when(userFeignApi.decreaseBorrowCount(1001L, dto.getRequestId())).thenReturn(Result.success());
        when(donateFeignApi.releaseStock(any(ReleaseStockRequest.class))).thenReturn(Result.success());

        BusinessException ex = assertThrows(BusinessException.class, () -> service.apply(dto));
        // 修复后：业务异常保留原始错误码与提示，不再被统一包装成 SYSTEM_ERROR
        assertEquals(ErrorCode.BORROW_LIMIT_EXCEEDED, ex.getCode());
        assertTrue(ex.getMessage().contains("额度"));
        // 关键：库存扣了但额度没占上，必须把库存放回去
        verify(donateFeignApi).releaseStock(any(ReleaseStockRequest.class));
        verify(baseMapper, never()).insert(any());
    }

    @Test
    @DisplayName("非热门教材：未知异常(非业务异常) → 仍统一包装成 SYSTEM_ERROR")
    void apply_normalPath_unknownError_shouldWrapAsSystemError() {
        BookInstanceDTO instance = new BookInstanceDTO();
        instance.setInstanceId(88L);
        instance.setTitle("Java 程序设计");

        when(userFeignApi.getUserStatus(1001L)).thenReturn(Result.success(normalUser(0)));
        when(baseMapper.selectCount(any())).thenReturn(0L);
        when(redisTemplate.hasKey("stock:" + dto.getIsbn())).thenReturn(false);
        when(donateFeignApi.deductStock(any(DeductStockRequest.class)))
                .thenReturn(Result.success(instance));
        // 模拟一个未知运行时异常（比如 DB 连接断），而非 BusinessException
        when(userFeignApi.increaseBorrowCount(1001L, dto.getRequestId()))
                .thenThrow(new RuntimeException("DB down"));
        when(userFeignApi.decreaseBorrowCount(1001L, dto.getRequestId())).thenReturn(Result.success());
        when(donateFeignApi.releaseStock(any(ReleaseStockRequest.class))).thenReturn(Result.success());

        BusinessException ex = assertThrows(BusinessException.class, () -> service.apply(dto));
        assertEquals(ErrorCode.SYSTEM_ERROR, ex.getCode());
        verify(donateFeignApi).releaseStock(any(ReleaseStockRequest.class));
    }

    // ============ 领取 / 归还 状态机 ============

    @Test
    @DisplayName("领取确认：PENDING_PICKUP → BORROWED，实体书状态同步")
    void pickupConfirm_shouldUpdateStatus() {
        BorrowRecord record = new BorrowRecord();
        record.setRecordNo("BR20260821-000001");
        record.setStatus("PENDING_PICKUP");
        record.setInstanceId(88L);
        when(baseMapper.selectOne(any())).thenReturn(record);

        var instance = new com.shelf.borrow.entity.BookInstance();
        instance.setId(88L);
        instance.setStatus("RESERVED");
        when(bookInstanceMapper.selectById(88L)).thenReturn(instance);

        service.pickupConfirm("BR20260821-000001");

        assertEquals("BORROWED", record.getStatus());
        assertEquals("BORROWED", instance.getStatus());
        assertNotNull(record.getDueDate());
        verify(baseMapper).updateById(record);
        verify(bookInstanceMapper).updateById(instance);
    }

    @Test
    @DisplayName("领取确认：状态不是 PENDING_PICKUP → 拒绝")
    void pickupConfirm_whenStatusInvalid_shouldThrow() {
        BorrowRecord record = new BorrowRecord();
        record.setStatus("BORROWED");
        when(baseMapper.selectOne(any())).thenReturn(record);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.pickupConfirm("BR20260821-000001"));
        assertEquals(ErrorCode.PARAM_ERROR, ex.getCode());
        verify(bookInstanceMapper, never()).updateById(any());
    }

    @Test
    @DisplayName("归还：BORROWED → RETURNED，恢复库存、释放额度")
    void returnBook_shouldRestoreStockAndQuota() {
        BorrowRecord record = new BorrowRecord();
        record.setRecordNo("BR20260821-000001");
        record.setStatus("BORROWED");
        record.setInstanceId(88L);
        record.setIsbn(dto.getIsbn());
        record.setUserId(1001L);
        record.setRequestId(dto.getRequestId());
        when(baseMapper.selectOne(any())).thenReturn(record);
        when(donateFeignApi.returnStock(any())).thenReturn(Result.success());
        when(userFeignApi.decreaseBorrowCount(1001L, dto.getRequestId())).thenReturn(Result.success());

        service.returnBook("BR20260821-000001");

        assertEquals("RETURNED", record.getStatus());
        assertNotNull(record.getReturnTime());
        verify(donateFeignApi).returnStock(any());
        verify(userFeignApi).decreaseBorrowCount(1001L, dto.getRequestId());
        verify(baseMapper).updateById(record);
    }

    @Test
    @DisplayName("归还：远程恢复库存失败 → 不改本地状态（本地事务回滚）")
    void returnBook_whenRemoteStockFail_shouldNotChangeStatus() {
        BorrowRecord record = new BorrowRecord();
        record.setRecordNo("BR20260821-000001");
        record.setStatus("BORROWED");
        record.setInstanceId(88L);
        when(baseMapper.selectOne(any())).thenReturn(record);
        when(donateFeignApi.returnStock(any()))
                .thenReturn(Result.error(ErrorCode.SYSTEM_ERROR, "库存服务挂了"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.returnBook("BR20260821-000001"));
        assertEquals(ErrorCode.SYSTEM_ERROR, ex.getCode());
        assertEquals("BORROWED", record.getStatus()); // 状态没被改成 RETURNED
        verify(baseMapper, never()).updateById(any());
    }
}
