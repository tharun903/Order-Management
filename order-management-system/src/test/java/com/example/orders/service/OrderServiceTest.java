package com.example.orders.service;

import com.example.orders.dto.OrderRequest;
import com.example.orders.dto.OrderResponse;
import com.example.orders.entity.Order;
import com.example.orders.entity.OrderStatus;
import com.example.orders.exception.OrderConflictException;
import com.example.orders.repository.OrderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    @Mock
    private OrderRepository orderRepository;

    @Mock
    private OrderProcessor orderProcessor;

    @InjectMocks
    private OrderService orderService;

    private OrderRequest request;

    @BeforeEach
    void setUp() {
        request = new OrderRequest();
        request.setCustomerEmail("buyer@example.com");
        request.setItems(java.util.List.of());
    }

    private Order sampleOrder(String key) {
        Order order = new Order();
        order.setId(1L);
        order.setCustomerEmail("buyer@example.com");
        order.setStatus(OrderStatus.PLACED);
        order.setTotalAmount(BigDecimal.valueOf(100));
        order.setIdempotencyKey(key);
        order.setCreatedAt(LocalDateTime.now());
        order.setUpdatedAt(LocalDateTime.now());
        return order;
    }

    @Test
    void placeOrder_returnsExistingOrder_whenIdempotencyKeyAlreadyUsed() {
        String key = "abc-123";
        Order existing = sampleOrder(key);
        when(orderRepository.findByIdempotencyKey(key)).thenReturn(Optional.of(existing));

        OrderResponse response = orderService.placeOrder(request, key);

        assertEquals(existing.getId(), response.getId());
        verify(orderProcessor, never()).attemptPlaceOrder(any(), anyString());
    }

    @Test
    void placeOrder_throws_whenIdempotencyKeyMissing() {
        assertThrows(IllegalArgumentException.class, () -> orderService.placeOrder(request, ""));
        assertThrows(IllegalArgumentException.class, () -> orderService.placeOrder(request, null));
    }

    @Test
    void placeOrder_retriesOnOptimisticLockConflict_thenSucceeds() {
        String key = "retry-key";
        when(orderRepository.findByIdempotencyKey(key)).thenReturn(Optional.empty());

        Order savedOrder = sampleOrder(key);
        // Fail twice with a concurrent-modification conflict, succeed on the 3rd attempt
        when(orderProcessor.attemptPlaceOrder(any(), eq_key(key)))
                .thenThrow(new ObjectOptimisticLockingFailureException("Product", 1L))
                .thenThrow(new ObjectOptimisticLockingFailureException("Product", 1L))
                .thenReturn(savedOrder);

        OrderResponse response = orderService.placeOrder(request, key);

        assertEquals(savedOrder.getId(), response.getId());
        verify(orderProcessor, times(3)).attemptPlaceOrder(any(), eq_key(key));
    }

    @Test
    void placeOrder_throwsConflict_afterMaxRetriesExceeded() {
        String key = "exhausted-key";
        when(orderRepository.findByIdempotencyKey(key)).thenReturn(Optional.empty());
        when(orderProcessor.attemptPlaceOrder(any(), eq_key(key)))
                .thenThrow(new ObjectOptimisticLockingFailureException("Product", 1L));

        assertThrows(OrderConflictException.class, () -> orderService.placeOrder(request, key));
        // MAX_RETRIES = 3 attempts total before giving up
        verify(orderProcessor, times(3)).attemptPlaceOrder(any(), eq_key(key));
    }

    @Test
    void updateStatus_rejectsInvalidTransition() {
        Order order = sampleOrder("k1");
        order.setStatus(OrderStatus.DELIVERED);
        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));

        assertThrows(OrderConflictException.class,
                () -> orderService.updateStatus(1L, OrderStatus.CANCELLED));
    }

    @Test
    void updateStatus_allowsValidTransition() {
        Order order = sampleOrder("k1");
        order.setStatus(OrderStatus.PLACED);
        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        when(orderRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        OrderResponse response = orderService.updateStatus(1L, OrderStatus.CONFIRMED);

        assertEquals(OrderStatus.CONFIRMED, response.getStatus());
    }

    // small helper to keep argument matcher readable
    private static String eq_key(String key) {
        return org.mockito.ArgumentMatchers.eq(key);
    }
}
