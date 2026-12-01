package com.shelf.borrow.consumer;

import com.rabbitmq.client.Channel;
import com.shelf.api.dto.donate.BookInstanceDTO;
import com.shelf.api.dto.donate.DeductStockRequest;
import com.shelf.api.dto.donate.ReleaseStockRequest;
import com.shelf.api.feign.donate.DonateFeignApi;
import com.shelf.api.feign.user.UserFeignApi;
import com.shelf.borrow.domain.dto.BorrowApplyMessage;
import com.shelf.borrow.entity.BorrowRecord;
import com.shelf.borrow.mapper.BorrowRecordMapper;
import com.shelf.borrow.service.DonateStockService;
import com.shelf.common.result.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.ValueOperations;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * MQ 消费者单元测试：正常落库 / requestId 幂等 / 唯一索引兜底并发重复申领。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BorrowApplyConsumerTest {

    @Mock private BorrowRecordMapper borrowRecordMapper;
    @Mock private DonateFeignApi donateFeignApi;
    @Mock private DonateStockService donateStockService;
    @Mock private UserFeignApi userFeignApi;
    @Mock private StringRedisTemplate redisTemplate;
    @Mock private Channel channel;
    @Mock private ValueOperations<String, String> valueOperations;
    @Mock private ZSetOperations<String, String> zSetOperations;

    @InjectMocks private BorrowApplyConsumer consumer;

    private BorrowApplyMessage msg;
    private Message amqpMessage;

    @BeforeEach
    void setUp() {
        msg = new BorrowApplyMessage();
        msg.setRecordNo("BR20260821-000001");
        msg.setRequestId("REQ-20260821-0001");
        msg.setUserId(1001L);
        msg.setIsbn("978-7-111-54493-7");

        MessageProperties props = new MessageProperties();
        props.setDeliveryTag(123L);
        amqpMessage = new Message("{}".getBytes(), props);

        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(redisTemplate.opsForZSet()).thenReturn(zSetOperations);
    }

    private BookInstanceDTO instance() {
        BookInstanceDTO dto = new BookInstanceDTO();
        dto.setInstanceId(88L);
        dto.setInstanceCode("BK-00088");
        dto.setTitle("Java 程序设计");
        dto.setLocation("A 区 3 架");
        return dto;
    }

    @Test
    @DisplayName("正常落库 → 生成记录、删 pending、热门排行+1、ACK")
    void handle_success_shouldAck() throws Exception {
        when(borrowRecordMapper.selectOne(any())).thenReturn(null);
        when(donateStockService.deductStock(any(DeductStockRequest.class))).thenReturn(instance());

        consumer.handle(msg, channel, amqpMessage);

        verify(borrowRecordMapper).insert(any(BorrowRecord.class));
        verify(redisTemplate).delete("borrow:pending:" + msg.getRecordNo());
        verify(zSetOperations).incrementScore("book:hot:rank", msg.getIsbn(), 1);
        verify(channel).basicAck(123L, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    @DisplayName("requestId 幂等命中(DB已有) → 直接 ACK，不重复扣库存")
    void handle_whenRequestIdExists_shouldSkip() throws Exception {
        BorrowRecord exist = new BorrowRecord();
        exist.setRequestId(msg.getRequestId());
        when(borrowRecordMapper.selectOne(any())).thenReturn(exist);

        consumer.handle(msg, channel, amqpMessage);

        verifyNoInteractions(donateStockService);
        verify(redisTemplate).delete("borrow:pending:" + msg.getRecordNo());
        verify(channel).basicAck(123L, false);
    }

    @Test
    @DisplayName("并发重复申领被唯一索引拦截 → 释放库存+额度、删 pending、按幂等 ACK 不进死信")
    void handle_whenDuplicateKey_shouldCompensateAndAck() throws Exception {
        BookInstanceDTO inst = instance();
        when(borrowRecordMapper.selectOne(any())).thenReturn(null);
        when(donateStockService.deductStock(any(DeductStockRequest.class))).thenReturn(inst);
        // 模拟 DB 唯一索引 uk_active_user_isbn 拦截
        doThrow(new DuplicateKeyException("Duplicate entry for key 'uk_active_user_isbn'"))
                .when(borrowRecordMapper).insert(any(BorrowRecord.class));
        when(donateFeignApi.releaseStock(any(ReleaseStockRequest.class))).thenReturn(Result.success());
        when(userFeignApi.decreaseBorrowCount(msg.getUserId(), msg.getRequestId())).thenReturn(Result.success());

        consumer.handle(msg, channel, amqpMessage);

        // 关键：多扣的库存和额度都要回滚
        verify(donateFeignApi).releaseStock(any(ReleaseStockRequest.class));
        verify(userFeignApi).decreaseBorrowCount(msg.getUserId(), msg.getRequestId());
        verify(redisTemplate).delete("borrow:pending:" + msg.getRecordNo());
        verify(channel).basicAck(123L, false);           // 按幂等成功确认
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean()); // 不进死信
        verify(zSetOperations, never()).incrementScore(anyString(), anyString(), anyDouble()); // 重复申领不加热门分
    }

    @Test
    @DisplayName("扣库存成功但本地落库抛其他异常 → 回滚库存、Nack 进死信")
    void handle_whenInsertFailsWithOtherError_shouldNack() throws Exception {
        BookInstanceDTO inst = instance();
        when(borrowRecordMapper.selectOne(any())).thenReturn(null);
        when(donateStockService.deductStock(any(DeductStockRequest.class))).thenReturn(inst);
        doThrow(new RuntimeException("DB 连接断"))
                .when(borrowRecordMapper).insert(any(BorrowRecord.class));
        when(donateFeignApi.releaseStock(any(ReleaseStockRequest.class))).thenReturn(Result.success());

        consumer.handle(msg, channel, amqpMessage);

        verify(borrowRecordMapper).delete(any());
        verify(donateFeignApi).releaseStock(any(ReleaseStockRequest.class));
        verify(channel).basicNack(123L, false, false);  // 进死信
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
    }
}
