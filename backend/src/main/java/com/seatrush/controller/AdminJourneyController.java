package com.seatrush.controller;

import com.seatrush.redisgate.ReconcileReport;
import com.seatrush.redisgate.SeatMaskService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/journeys")
public class AdminJourneyController {

    private final SeatMaskService seatMaskService;

    public AdminJourneyController(SeatMaskService seatMaskService) {
        this.seatMaskService = seatMaskService;
    }

    @PostMapping("/{id}/reconcile")
    public ResponseEntity<ReconcileReport> reconcile(
            @PathVariable Long id,
            @RequestParam(defaultValue = "false") boolean fix
    ) {
        return ResponseEntity.ok(seatMaskService.reconcile(id, fix));
    }
}
