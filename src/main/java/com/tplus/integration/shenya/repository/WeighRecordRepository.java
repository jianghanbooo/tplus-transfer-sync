package com.tplus.integration.shenya.repository;

import com.tplus.integration.shenya.entity.WeighRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 称重记录数据访问
 */
public interface WeighRecordRepository extends JpaRepository<WeighRecord, String> {

    /**
     * 按过磅时间区间查询
     *
     * @param start 开始时间(含)
     * @param end   结束时间(不含)
     * @return 记录列表
     */
    List<WeighRecord> findByWeighTimeBetweenOrderByWeighTimeAsc(LocalDateTime start, LocalDateTime end);

    /**
     * 按过磅时间区间查询(左开右闭)，用于批次统计窗口
     */
    List<WeighRecord> findByWeighTimeAfterAndWeighTimeLessThanEqualOrderByWeighTimeAsc(
            LocalDateTime start, LocalDateTime end);

    /**
     * 按批号查询
     *
     * @param batchNo 批号
     * @return 记录列表
     */
    List<WeighRecord> findByBatchNoOrderByWeighTimeAsc(String batchNo);

    /**
     * 统计时间区间内的记录数
     *
     * @param start 开始时间(含)
     * @param end   结束时间(不含)
     * @return 记录数
     */
    long countByWeighTimeBetween(LocalDateTime start, LocalDateTime end);

    /**
     * 按批号汇总称重记录(与日期窗口无关，适合跨天/跨月批次)
     *
     * @return 每行: 批号, 记录数, 首次过磅, 末次过磅, 毛重合计, 皮重合计, 净重合计
     */
    @Query("select w.batchNo, count(w), min(w.weighTime), max(w.weighTime),"
            + " sum(w.grossWeight), sum(w.tareWeight), sum(w.netWeight)"
            + " from WeighRecord w where w.batchNo is not null and w.batchNo <> ''"
            + " group by w.batchNo order by max(w.weighTime) desc")
    List<Object[]> summarizeByBatch();

    /** 按批号删除该批次全部称重记录(用于清除进货单找不到的错号批次) */
    @Modifying
    @Transactional
    @Query("delete from WeighRecord w where w.batchNo = ?1")
    int deleteByBatchNo(String batchNo);

    long countByBatchNo(String batchNo);
}
