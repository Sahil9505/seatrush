package com.seatrush.service;

import com.seatrush.exception.IdempotencyConflictException;
import com.seatrush.exception.IdempotencyInProgressException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;

@Service
public class IdempotencyService {

    private final JdbcTemplate jdbcTemplate;

    public IdempotencyService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public sealed interface ClaimResult permits ClaimResult.Claimed, ClaimResult.Replayed {
        record Claimed() implements ClaimResult {}
        record Replayed(int statusCode, String body) implements ClaimResult {}
    }

    private record StoredRow(String requestHash, Integer responseStatus, String responseBody) {}

    /**
     * Claims an idempotency key for (userId, idemKey, requestHash).
     * If the key already exists:
     * - hash differs -> throws 422 IDEMPOTENCY_CONFLICT
     * - hash same & response_status set -> returns ClaimResult.Replayed
     * - hash same & in flight -> throws 409 IDEMPOTENCY_IN_PROGRESS unless expired (>30s), in which case takeover succeeds.
     */
    public ClaimResult claim(Long userId, String idemKey, String requestHash) {
        while (true) {
            boolean inserted = tryInsertClaim(userId, idemKey, requestHash);
            if (inserted) {
                return new ClaimResult.Claimed();
            }

            // Duplicate key: inspect existing row
            StoredRow row = readRow(userId, idemKey);
            if (row == null) {
                // Rare race where duplicate was deleted (e.g. 5xx failure cleanup), retry claim loop
                continue;
            }

            String existingHash = row.requestHash() != null ? row.requestHash().trim() : "";
            if (!existingHash.equals(requestHash)) {
                throw new IdempotencyConflictException("Payload hash differs from original request for this idempotency key");
            }

            if (row.responseStatus() != null) {
                return new ClaimResult.Replayed(row.responseStatus(), row.responseBody());
            }

            // response_status is NULL (in flight) -> try takeover if older than 30s
            boolean takenOver = tryTakeover(userId, idemKey);
            if (takenOver) {
                return new ClaimResult.Claimed();
            }

            throw new IdempotencyInProgressException("Request is currently being processed", 1);
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean tryInsertClaim(Long userId, String idemKey, String requestHash) {
        try {
            jdbcTemplate.update(
                "INSERT INTO idempotency_keys (user_id, idem_key, request_hash, created_at, response_status, response_body) " +
                "VALUES (?, ?, ?, NOW(), NULL, NULL)",
                userId, idemKey, requestHash
            );
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        } catch (DataIntegrityViolationException e) {
            if (isDuplicateKeyViolation(e)) {
                return false;
            }
            throw e;
        }
    }

    private StoredRow readRow(Long userId, String idemKey) {
        return jdbcTemplate.query(
            "SELECT request_hash, response_status, response_body FROM idempotency_keys WHERE user_id = ? AND idem_key = ?",
            rs -> {
                if (rs.next()) {
                    return new StoredRow(
                        rs.getString("request_hash"),
                        rs.getObject("response_status", Integer.class),
                        rs.getString("response_body")
                    );
                }
                return null;
            },
            userId, idemKey
        );
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean tryTakeover(Long userId, String idemKey) {
        int updated = jdbcTemplate.update(
            "UPDATE idempotency_keys SET created_at = NOW() " +
            "WHERE user_id = ? AND idem_key = ? AND response_status IS NULL AND created_at < TIMESTAMPADD(SECOND, -30, NOW())",
            userId, idemKey
        );
        return updated == 1;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void complete(Long userId, String idemKey, int responseStatus, String responseBody) {
        jdbcTemplate.update(
            "UPDATE idempotency_keys SET response_status = ?, response_body = ? WHERE user_id = ? AND idem_key = ?",
            responseStatus, responseBody, userId, idemKey
        );
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void delete(Long userId, String idemKey) {
        jdbcTemplate.update(
            "DELETE FROM idempotency_keys WHERE user_id = ? AND idem_key = ?",
            userId, idemKey
        );
    }

    private boolean isDuplicateKeyViolation(Throwable t) {
        if (t instanceof DuplicateKeyException) {
            return true;
        }
        while (t != null) {
            if (t instanceof SQLException sqlEx) {
                int err = sqlEx.getErrorCode();
                String state = sqlEx.getSQLState();
                if (err == 1062 || "23505".equals(state)) {
                    return true;
                }
            }
            t = t.getCause();
        }
        return false;
    }
}
