package com.seatrush.redisgate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Loads and verifies Redis seat masks for active OPEN journeys on application startup.
 * Disabled in test profiles.
 */
@Component
@Profile("!test & !mysqltest & !redistest")
@ConditionalOnProperty(name = "seatrush.booking.gate", havingValue = "redis")
public class RedisGateStartupRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(RedisGateStartupRunner.class);

    private final JdbcTemplate jdbcTemplate;
    private final SeatMaskService seatMaskService;

    public RedisGateStartupRunner(JdbcTemplate jdbcTemplate, SeatMaskService seatMaskService) {
        this.jdbcTemplate = jdbcTemplate;
        this.seatMaskService = seatMaskService;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<Long> openJourneyIds = jdbcTemplate.queryForList(
                "SELECT id FROM journeys WHERE status = 'OPEN' AND travel_date >= CURRENT_DATE ORDER BY id ASC",
                Long.class
        );

        for (Long journeyId : openJourneyIds) {
            try {
                seatMaskService.loadIfAbsent(journeyId);
                ReconcileReport report = seatMaskService.reconcile(journeyId, false);
                if (report.mismatchCount() > 0) {
                    log.warn("Startup Redis gate check for journey {}: {} mismatch(es) detected",
                            journeyId, report.mismatchCount());
                } else {
                    log.info("Startup Redis gate check for journey {}: 0 mismatches", journeyId);
                }
            } catch (Exception e) {
                log.error("Startup Redis gate check failed for journey {}: {}", journeyId, e.getMessage());
            }
        }
    }
}
