package com.helio.goldenrecord.ingest;

/** Input that cannot be processed. The code must never contain field values. */
public class BadRecordException extends RuntimeException {
    public BadRecordException(String code) {
        super(code);
    }
}
