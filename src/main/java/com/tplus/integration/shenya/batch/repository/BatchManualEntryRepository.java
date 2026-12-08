package com.tplus.integration.shenya.batch.repository;

import com.tplus.integration.shenya.batch.entity.BatchManualEntry;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 批次补录数据访问
 */
public interface BatchManualEntryRepository extends JpaRepository<BatchManualEntry, String> {
}
