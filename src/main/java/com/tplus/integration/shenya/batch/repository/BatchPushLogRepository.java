package com.tplus.integration.shenya.batch.repository;

import com.tplus.integration.shenya.batch.entity.BatchPushLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 批次单推送日志数据访问
 */
public interface BatchPushLogRepository extends JpaRepository<BatchPushLog, Long> {

    Optional<BatchPushLog> findTopByBatchNoAndBizDateAndStatusOrderByIdDesc(
            String batchNo, LocalDate bizDate, String status);

    Optional<BatchPushLog> findTopByBatchNoAndStatusOrderByIdDesc(String batchNo, String status);

    Optional<BatchPushLog> findTopByBatchNoOrderByIdDesc(String batchNo);

    List<BatchPushLog> findByBizDateOrderByIdAsc(LocalDate bizDate);

    @Query("select distinct l.batchNo from BatchPushLog l where l.status = 'SUCCESS'")
    List<String> findSuccessBatchNos();

    @Modifying
    @Transactional
    @Query("delete from BatchPushLog l where l.batchNo = ?1")
    int deleteByBatchNo(String batchNo);
}
