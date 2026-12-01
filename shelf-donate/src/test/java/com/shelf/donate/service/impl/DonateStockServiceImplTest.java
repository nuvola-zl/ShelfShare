package com.shelf.donate.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.shelf.api.dto.donate.BookInstanceDTO;
import com.shelf.common.code.ErrorCode;
import com.shelf.common.exception.BusinessException;
import com.shelf.donate.entity.BookInstance;
import com.shelf.donate.entity.BookSku;
import com.shelf.donate.mapper.BookInstanceMapper;
import com.shelf.donate.mapper.BookSkuMapper;
import com.shelf.donate.mapper.CourseBookMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 库存核心逻辑单元测试：乐观锁扣减 / FIFO 分配 / 幂等释放归还。
 * 纯 Mockito，不连数据库。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DonateStockServiceImplTest {

    @Mock private BookSkuMapper bookSkuMapper;
    @Mock private BookInstanceMapper bookInstanceMapper;
    @Mock private CourseBookMapper courseBookMapper;
    @InjectMocks private DonateStockServiceImpl service;

    private static final String ISBN = "978-7-111-54493-7";

    private BookSku sku(int available, int version) {
        BookSku s = new BookSku();
        s.setId(1L);
        s.setIsbn(ISBN);
        s.setTitle("Java 程序设计");
        s.setAvailableStock(available);
        s.setVersion(version);
        return s;
    }

    private BookInstance instance(Long id, String status) {
        BookInstance b = new BookInstance();
        b.setId(id);
        b.setInstanceCode("BOOK-202608-00001");
        b.setIsbn(ISBN);
        b.setStatus(status);
        b.setLocation("A 区 3 架");
        return b;
    }

    @BeforeEach
    void setUp() {
        when(bookSkuMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(sku(10, 1));
    }

    // ============ 扣减 ============

    @Test
    @DisplayName("库存充足 → 乐观锁扣减 + FIFO 拿到实体书 + 状态置 RESERVED")
    void deductStock_success_shouldReserveFifoInstance() {
        when(bookSkuMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
        BookInstance inst = instance(88L, "AVAILABLE");
        when(bookInstanceMapper.selectAvailableForUpdate(ISBN)).thenReturn(inst);

        BookInstanceDTO dto = service.deductStock(ISBN, 1001L);

        assertEquals(88L, dto.getInstanceId());
        assertEquals("Java 程序设计", dto.getTitle());
        assertEquals("A 区 3 架", dto.getLocation());
        assertEquals("RESERVED", inst.getStatus());      // 关键：分配后锁定状态
        assertEquals(1001L, inst.getReservedBy());       // 关键：记录预占人
        verify(bookInstanceMapper).updateById(inst);
    }

    @Test
    @DisplayName("SKU 不存在 → 抛库存不足")
    void deductStock_whenSkuMissing_shouldThrow() {
        when(bookSkuMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.deductStock(ISBN, 1001L));
        assertEquals(ErrorCode.PARAM_ERROR, ex.getCode());
        verify(bookSkuMapper, never()).update(any(), any(Wrapper.class));
    }

    @Test
    @DisplayName("可用库存为 0 → 抛库存不足，不执行扣减")
    void deductStock_whenStockZero_shouldThrow() {
        when(bookSkuMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(sku(0, 1));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.deductStock(ISBN, 1001L));
        assertEquals(ErrorCode.PARAM_ERROR, ex.getCode());
        verify(bookSkuMapper, never()).update(any(), any(Wrapper.class));
    }

    @Test
    @DisplayName("乐观锁冲突(并发下 update 返回 0) → 抛扣减冲突，不分配实体书")
    void deductStock_whenVersionConflict_shouldThrow() {
        when(bookSkuMapper.update(isNull(), any(Wrapper.class))).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.deductStock(ISBN, 1001L));
        assertEquals(ErrorCode.SYSTEM_ERROR, ex.getCode());
        assertTrue(ex.getMessage().contains("冲突"));
        verify(bookInstanceMapper, never()).selectAvailableForUpdate(anyString());
    }

    @Test
    @DisplayName("SKU 有库存但无 AVAILABLE 实体书 → 抛数据异常")
    void deductStock_whenNoInstance_shouldThrow() {
        when(bookSkuMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
        when(bookInstanceMapper.selectAvailableForUpdate(ISBN)).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.deductStock(ISBN, 1001L));
        assertEquals(ErrorCode.SYSTEM_ERROR, ex.getCode());
        assertTrue(ex.getMessage().contains("实体书分配失败"));
    }

    // ============ 释放（申领补偿）============

    @Test
    @DisplayName("释放库存：RESERVED 状态 → 改回 AVAILABLE 并回补 SKU 库存")
    void releaseStock_shouldMakeAvailableAndRestoreSku() {
        BookInstance inst = instance(88L, "RESERVED");
        when(bookInstanceMapper.selectById(88L)).thenReturn(inst);
        when(bookSkuMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        service.releaseStock(88L, ISBN);

        assertEquals("AVAILABLE", inst.getStatus());
        verify(bookInstanceMapper).updateById(inst);
        verify(bookSkuMapper).update(isNull(), any(Wrapper.class));
    }

    @Test
    @DisplayName("释放库存：状态已是 AVAILABLE → 幂等跳过，不重复回补")
    void releaseStock_whenAlreadyAvailable_shouldSkip() {
        BookInstance inst = instance(88L, "AVAILABLE");
        when(bookInstanceMapper.selectById(88L)).thenReturn(inst);

        service.releaseStock(88L, ISBN);

        verify(bookInstanceMapper, never()).updateById(any());
        verify(bookSkuMapper, never()).update(any(), any(Wrapper.class));
    }

    // ============ 归还 ============

    @Test
    @DisplayName("归还入库：BORROWED → AVAILABLE 并回补库存")
    void returnStock_shouldRestore() {
        BookInstance inst = instance(88L, "BORROWED");
        when(bookInstanceMapper.selectById(88L)).thenReturn(inst);
        when(bookSkuMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        service.returnStock(88L, ISBN);

        assertEquals("AVAILABLE", inst.getStatus());
        verify(bookSkuMapper).update(isNull(), any(Wrapper.class));
    }

    @Test
    @DisplayName("归还入库：OVERDUE 也能归还")
    void returnStock_whenOverdue_shouldRestore() {
        BookInstance inst = instance(88L, "OVERDUE");
        when(bookInstanceMapper.selectById(88L)).thenReturn(inst);
        when(bookSkuMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        service.returnStock(88L, ISBN);

        assertEquals("AVAILABLE", inst.getStatus());
    }

    @Test
    @DisplayName("归还入库：状态 AVAILABLE(未借出) → 幂等跳过")
    void returnStock_whenNotBorrowed_shouldSkip() {
        BookInstance inst = instance(88L, "AVAILABLE");
        when(bookInstanceMapper.selectById(88L)).thenReturn(inst);

        service.returnStock(88L, ISBN);

        verify(bookInstanceMapper, never()).updateById(any());
        verify(bookSkuMapper, never()).update(any(), any(Wrapper.class));
    }
}
