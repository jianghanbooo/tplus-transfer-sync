package com.tplus.integration.repository;

import com.tplus.integration.entity.OrderRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 订单记录数据访问层
 * <p>
 * 提供对order_record表的基本CRUD操作。
 * Spring Data JPA自动实现,无需手写SQL。
 * </p>
 */
@Repository
public interface OrderRecordRepository extends JpaRepository<OrderRecord, Long> {

    /** 根据订单编码查找(用于去重判断) */
    Optional<OrderRecord> findByOrderNo(String orderNo);

    /** 查询所有待推送的订单 */
    List<OrderRecord> findBySyncStatus(String syncStatus);

    /** 检查订单编码是否已存在(去重) */
    boolean existsByOrderNo(String orderNo);
}
