package com.taskforge.core.scheduling;

import com.taskforge.core.model.ScheduleKind;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.zone.ZoneOffsetTransition;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.scheduling.support.CronExpression;

public final class CronNextRunCalculator {

    public static final int MAX_PREVIEW_COUNT = 20;
    private static final int MAX_RESOLUTION_STEPS = 1_000;

    private final Clock clock;

    public CronNextRunCalculator(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public Instant nextRunAt(
            ScheduleKind scheduleKind,
            String cronExpression,
            Instant oneTimeAt,
            String timeZone) {
        return nextRunAt(scheduleKind, cronExpression, oneTimeAt, timeZone, clock.instant());
    }

    public Instant nextRunAt(
            ScheduleKind scheduleKind,
            String cronExpression,
            Instant oneTimeAt,
            String timeZone,
            Instant referenceInstant) {
        Objects.requireNonNull(scheduleKind, "scheduleKind must not be null");
        Objects.requireNonNull(referenceInstant, "referenceInstant must not be null");
        return switch (scheduleKind) {
            case MANUAL -> null;
            case ONCE -> oneTimeAt;
            case CRON -> nextCronAfter(cronExpression, timeZone, referenceInstant);
        };
    }

    public Optional<Instant> nextAfter(
            ScheduleKind scheduleKind,
            String cronExpression,
            Instant oneTimeAt,
            String timeZone,
            Instant referenceInstant) {
        Objects.requireNonNull(scheduleKind, "scheduleKind must not be null");
        Objects.requireNonNull(referenceInstant, "referenceInstant must not be null");
        return switch (scheduleKind) {
            case MANUAL -> Optional.empty();
            case ONCE ->
                    Optional.ofNullable(oneTimeAt)
                            .filter(oneTime -> oneTime.isAfter(referenceInstant));
            case CRON ->
                    Optional.ofNullable(
                            nextCronAfter(cronExpression, timeZone, referenceInstant));
        };
    }

    public List<Instant> preview(
            ScheduleKind scheduleKind,
            String cronExpression,
            Instant oneTimeAt,
            String timeZone,
            int count) {
        Objects.requireNonNull(scheduleKind, "scheduleKind must not be null");
        if (count < 1) {
            throw new IllegalArgumentException("count must be at least 1");
        }
        List<Instant> times = new ArrayList<>();
        Instant cursor = clock.instant();
        while (times.size() < count) {
            Optional<Instant> next =
                    nextAfter(scheduleKind, cronExpression, oneTimeAt, timeZone, cursor);
            if (next.isEmpty()) {
                break;
            }
            times.add(next.get());
            cursor = next.get();
        }
        return List.copyOf(times);
    }

    public static Instant nextCronAfter(
            String cronExpression, String timeZone, Instant referenceInstant) {
        Objects.requireNonNull(cronExpression, "cronExpression must not be null");
        Objects.requireNonNull(timeZone, "timeZone must not be null");
        Objects.requireNonNull(referenceInstant, "referenceInstant must not be null");

        CronExpression cron = CronExpression.parse(cronExpression);
        ZoneId zone = ZoneId.of(timeZone);
        LocalDateTime seed = LocalDateTime.ofInstant(referenceInstant, zone);
        for (int step = 0; step < MAX_RESOLUTION_STEPS; step++) {
            LocalDateTime nextLocal = cron.next(seed);
            if (nextLocal == null) {
                return null;
            }
            Instant candidate = nextLocal.atZone(zone).toInstant();
            if (candidate.isAfter(referenceInstant)) {
                return candidate;
            }
            LocalDateTime overlapEnd = overlapLocalEndAt(zone, referenceInstant);
            if (overlapEnd != null && seed.isBefore(overlapEnd)) {
                seed = overlapEnd.minusNanos(1);
            } else {
                seed = nextLocal;
            }
        }
        throw new IllegalStateException("Could not resolve the next cron occurrence");
    }

    private static LocalDateTime overlapLocalEndAt(ZoneId zone, Instant referenceInstant) {
        ZoneOffsetTransition transition =
                zone.getRules().previousTransition(referenceInstant.plusNanos(1));
        if (transition == null || !transition.isOverlap()) {
            return null;
        }
        return transition.getDateTimeBefore();
    }
}
