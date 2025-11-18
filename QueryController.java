package com.distributed.controller;

import com.distributed.service.QueryAnalyzerService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Exposes the REST endpoint to accept SQL queries.
 *
 * POST /api/query
 * body: { "sql": "SELECT ..." }
 *
 * Response: JSON (structure will depend on the service implementation)
 */
@RestController
@CrossOrigin(origins = "*")
@RequestMapping("/api/query")
public class QueryController {

    private final QueryAnalyzerService analyzerService;

    public QueryController(QueryAnalyzerService analyzerService) {
        this.analyzerService = analyzerService;
    }

    @PostMapping
    public ResponseEntity<?> executeQuery(@RequestBody QueryRequest request) {
        if (request == null || request.getSql() == null || request.getSql().trim().isEmpty()) {
            return ResponseEntity.badRequest().body(
                    java.util.Map.of("error", "Empty SQL provided"));
        }

        try {
            Object result = analyzerService.processQuery(request.getSql().trim());
            return ResponseEntity.ok(result);
        } catch (Exception ex) {
            ex.printStackTrace();
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(java.util.Map.of("error", ex.getMessage()));
        }
    }
}
