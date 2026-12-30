package com.helio.goldenrecord.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.helio.goldenrecord.config.ApiException;
import com.helio.goldenrecord.config.Caller;
import com.helio.goldenrecord.ingest.IngestService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Accepts the export files exactly as the source API returns them, one page per call. */
@RestController
@RequestMapping("/v1/ingest")
public class IngestController {
    private final IngestService service;

    public IngestController(IngestService service) {
        this.service = service;
    }

    @PostMapping("/members")
    IngestService.Summary members(Caller caller, @RequestBody JsonNode page,
            @RequestHeader(value = "X-Source-System", defaultValue = "member-api") String source) {
        caller.requireAdmin();
        return service.ingestMembers(caller.tenant(), valid(source), page);
    }

    @PostMapping("/claims")
    IngestService.Summary claims(Caller caller, @RequestBody JsonNode page,
            @RequestHeader(value = "X-Source-System", defaultValue = "member-api") String source) {
        caller.requireAdmin();
        return service.ingestClaims(caller.tenant(), valid(source), page);
    }

    private static String valid(String source) {
        if (!source.matches("[a-z0-9-]{1,40}")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SOURCE_SYSTEM");
        }
        return source;
    }
}
