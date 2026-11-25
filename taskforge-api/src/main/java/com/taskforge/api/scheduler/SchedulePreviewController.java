package com.taskforge.api.scheduler;

import com.taskforge.api.scheduler.dto.SchedulePreviewResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/schedules")
public class SchedulePreviewController {

    private final SchedulePreviewService previewService;

    public SchedulePreviewController(SchedulePreviewService previewService) {
        this.previewService = previewService;
    }

    @GetMapping("/preview")
    public SchedulePreviewResponse preview(
            @RequestParam(required = false) String cron,
            @RequestParam(required = false) String timeZone,
            @RequestParam(defaultValue = "5") int count) {
        return previewService.preview(cron, timeZone, count);
    }
}
