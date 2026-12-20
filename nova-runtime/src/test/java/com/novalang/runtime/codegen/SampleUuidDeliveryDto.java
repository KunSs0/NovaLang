package com.novalang.runtime.codegen;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 测试用顶层 Java DTO，模拟含 UUID、泛型集合与可空尾参数的 6 参构造器。
 */
public final class SampleUuidDeliveryDto {

    private final UUID id;
    private final String item;
    private final String op;
    private final List<String> records;
    private final Map<String, String> extras;
    private final Object snapshot;

    public SampleUuidDeliveryDto(
            UUID id,
            String item,
            String op,
            List<String> records,
            Map<String, String> extras,
            Object snapshot
    ) {
        this.id = id;
        this.item = item;
        this.op = op;
        this.records = records;
        this.extras = extras;
        this.snapshot = snapshot;
    }

    public UUID getId() {
        return id;
    }

    public List<String> getRecords() {
        return records;
    }
}
