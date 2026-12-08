package com.tplus.integration.shenya.batch.model;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 批次单推送结果
 */
@Data
public class BatchPushResult {

    private int total;
    private int success;
    private int failed;
    private int skipped;

    private List<String> messages = new ArrayList<String>();
}
