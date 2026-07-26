package com.example.orders.service;

import com.example.orders.dto.OrderItemRequest;
import com.example.orders.dto.OrderRequest;
import com.example.orders.entity.Order;
import com.example.orders.entity.OrderItem;
import com.example.orders.entity.OrderStatus;
import com.example.orders.entity.Product;
import com.example.orders.exception.InsufficientStockException;
import com.example.orders.exception.ResourceNotFoundException;
import com.example.orders.repository.OrderRepository;
import com.example.orders.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Performs ONE attempt at placing an order inside its own transaction.
 * Kept in a separate Spring bean (rather than a private method on OrderService)
 * so that Spring's @Transactional proxy is actually invoked when the retry
 * loop in OrderService calls it - self-invocation of @Transactional methods
 * on the same bean silently bypasses the proxy and would not roll back correctly.
 *
 * Each attempt:
 *  1. Re-reads each Product row (with its current @Version).
 *  2. Validates stock.
 *  3. Decrements stock and saves - Hibernate's UPDATE ... WHERE version = ?
 *     will affect 0 rows if another transaction updated the product first,
 *     which JPA surfaces as OptimisticLockingFailureException.
 *  4. Creates the Order + OrderItems.
 *
 * If step 3 throws, the transaction rolls back and OrderService retries the
 * whole attempt against fresh data.
 */
@Component
@RequiredArgsConstructor
public class OrderProcessor {

    private final ProductRepository productRepository;
    private final OrderRepository orderRepository;

    @Transactional
    public Order attemptPlaceOrder(OrderRequest request, String idempotencyKey) {
        Order order = new Order();
        order.setCustomerEmail(request.getCustomerEmail());
        order.setStatus(OrderStatus.PLACED);
        order.setIdempotencyKey(idempotencyKey);
        order.setCreatedAt(LocalDateTime.now());
        order.setUpdatedAt(LocalDateTime.now());

        BigDecimal total = BigDecimal.ZERO;

        for (OrderItemRequest itemReq : request.getItems()) {
            Product product = productRepository.findById(itemReq.getProductId())
                    .orElseThrow(() -> new ResourceNotFoundException(
                            "Product not found with id: " + itemReq.getProductId()));

            if (product.getStockQuantity() < itemReq.getQuantity()) {
                throw new InsufficientStockException(
                        "Insufficient stock for product '" + product.getName() + "'. Available: "
                                + product.getStockQuantity() + ", requested: " + itemReq.getQuantity());
            }

            product.setStockQuantity(product.getStockQuantity() - itemReq.getQuantity());
            // save() triggers the version-checked UPDATE; throws on concurrent conflict
            productRepository.save(product);

            OrderItem item = new OrderItem();
            item.setProduct(product);
            item.setQuantity(itemReq.getQuantity());
            item.setUnitPrice(product.getPrice());
            order.addItem(item);

            total = total.add(product.getPrice().multiply(BigDecimal.valueOf(itemReq.getQuantity())));
        }

        order.setTotalAmount(total);
        return orderRepository.save(order);
    }
}
