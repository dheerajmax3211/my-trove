package com.personalplatform.waitingon.item;

import com.personalplatform.sql.UuidV7;
import com.personalplatform.waitingon.common.Plurals;
import com.personalplatform.waitingon.escalation.EscalationPlan;
import com.personalplatform.waitingon.escalation.Letter;
import com.personalplatform.waitingon.escalation.Tone;
import com.personalplatform.waitingon.inbound.ReplyAddresses;
import com.personalplatform.waitingon.item.ItemExceptions.FollowUpUnavailableException;
import com.personalplatform.waitingon.item.ItemExceptions.InvalidStateException;
import com.personalplatform.waitingon.item.ItemExceptions.ItemNotFoundException;
import com.personalplatform.waitingon.workflow.FollowUpScheduler;
import com.personalplatform.waitingon.workflow.FollowUpState;
import com.personalplatform.waitingon.workflow.FollowUpWorkflow;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * User-facing operations. Every method takes the caller's uid and only ever touches that user's rows.
 *
 * <p>Consistency rule: the database is the source of truth. User actions (resolve, cancel) are written to Postgres
 * first and the workflow is signalled afterwards on a best-effort basis; if the signal is lost the workflow notices
 * at its next activity (which reads the item and stops when it is already closed). Creating and snoozing need the
 * workflow, so a scheduler failure rolls the transaction back and the caller gets a 503.
 */
@Service
public class ItemService {

    private static final Logger LOG = LoggerFactory.getLogger(ItemService.class);
    private static final DateTimeFormatter TIMELINE_DATE = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH);

    private final ItemRepository items;
    private final EventRepository events;
    private final FollowUpScheduler scheduler;
    private final ItemLetters letters;
    private final Clock clock;

    public ItemService(ItemRepository items, EventRepository events, FollowUpScheduler scheduler, ItemLetters letters,
            Clock clock) {
        this.items = items;
        this.events = events;
        this.scheduler = scheduler;
        this.letters = letters;
        this.clock = clock;
    }

    public record NewItem(String title, String counterparty, String counterpartyEmail, ItemCategory category,
            java.math.BigDecimal amount, String currency, LocalDate expectedBy, EscalationPlan plan) {
    }

    /** Changes to an open item. Null fields are left as they are. */
    public record EditItem(String title, String counterparty, String counterpartyEmail, java.math.BigDecimal amount,
            String currency, LocalDate expectedBy, EscalationPlan plan) {
    }

    /**
     * An item with its follow-up as of now: {@code followUp} is the live workflow state when Temporal answered, and
     * {@code nextStep} is what happens next (from the workflow, or from the stored plan when it did not answer).
     */
    public record ItemDetail(WaitingItem item, String replyAddress, Optional<FollowUpState> followUp,
            Optional<NextStep> nextStep) {
    }

    @Transactional
    public WaitingItem create(String ownerUid, NewItem n) {
        if (n.amount() != null && n.currency() == null) {
            throw new IllegalArgumentException("currency is required when amount is given");
        }
        OffsetDateTime now = OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS); // what PostgreSQL stores
        long daysUntil = ChronoUnit.DAYS.between(LocalDate.now(clock), n.expectedBy());
        EscalationPlan plan = n.plan() != null ? n.plan() : EscalationPlan.defaultFor(n.category(), daysUntil);
        UUID id = UuidV7.next();
        WaitingItem item = new WaitingItem(id, ownerUid, n.title().strip(), n.counterparty().strip(),
                n.counterpartyEmail(), n.category(), n.amount(), n.currency(), n.expectedBy(), ItemStatus.OPEN, null,
                ReplyAddresses.newToken(), FollowUpWorkflow.workflowIdFor(id), plan, now, now, null);
        items.insert(item);
        events.append(id, ownerUid, EventType.CREATED,
                "Now waiting on " + item.counterparty() + " for: " + item.title(),
                "Expected by " + TIMELINE_DATE.format(item.expectedBy()) + ". Nudge after day " + plan.nudgeAfterDays() + ", escalate after day "
                        + plan.escalateAfterDays() + (plan.hasFinalNotice()
                                ? ", final notice after day " + plan.finalNoticeAfterDays() : "")
                        + ", expire after day " + plan.expireAfterDays() + ".",
                null, now);
        scheduler.start(item); // failure rolls back the insert
        return item;
    }

    /**
     * One page of items, each with its follow-up. Active items' workflows are queried in parallel; when the first query
     * fails (Temporal unreachable) the rest are not attempted and every item falls back to its plan.
     */
    public List<ItemDetail> list(String ownerUid, Set<ItemStatus> statuses, int limit, int offset) {
        List<WaitingItem> page = items.list(ownerUid, statuses, Math.min(Math.max(limit, 1), 100),
                Math.max(offset, 0));
        Map<UUID, Optional<FollowUpState>> states = states(page.stream()
                .filter(i -> !i.status().isTerminal()).map(WaitingItem::id).toList());
        return page.stream().map(i -> detail(i, states.getOrDefault(i.id(), Optional.empty()))).toList();
    }

    public ItemDetail get(String ownerUid, UUID id) {
        return detailOf(require(ownerUid, id));
    }

    /** The item with its live follow-up (queried when the item is active). */
    public ItemDetail detailOf(WaitingItem item) {
        return detail(item, item.status().isTerminal() ? Optional.empty() : safeState(item.id()));
    }

    private ItemDetail detail(WaitingItem item, Optional<FollowUpState> state) {
        return new ItemDetail(item, letters.replyAddress(item), state, NextStep.of(item, state, clock.instant()));
    }

    private Map<UUID, Optional<FollowUpState>> states(List<UUID> ids) {
        Map<UUID, Optional<FollowUpState>> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        UUID first = ids.getFirst();
        try {
            out.put(first, scheduler.state(first));
        } catch (RuntimeException e) {
            LOG.debug("Follow-up state unavailable, listing from plans: {}", e.toString());
            return out;
        }
        List<UUID> rest = ids.subList(1, ids.size());
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Optional<FollowUpState>>> futures = rest.stream()
                    .map(id -> pool.submit(() -> safeState(id))).toList();
            for (int i = 0; i < rest.size(); i++) {
                out.put(rest.get(i), futures.get(i).get());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            LOG.debug("Follow-up state query failed: {}", e.toString()); // safeState does not throw
        }
        return out;
    }

    @Transactional
    public WaitingItem resolve(String ownerUid, UUID id, String outcome) {
        return close(ownerUid, id, ItemStatus.RESOLVED, EventType.RESOLVED,
                outcome == null || outcome.isBlank() ? "Resolved" : outcome.strip());
    }

    @Transactional
    public WaitingItem cancel(String ownerUid, UUID id) {
        return close(ownerUid, id, ItemStatus.CANCELLED, EventType.CANCELLED, "Cancelled by owner");
    }

    private WaitingItem close(String ownerUid, UUID id, ItemStatus to, EventType type, String outcome) {
        WaitingItem item = require(ownerUid, id);
        OffsetDateTime now = OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS); // what PostgreSQL stores
        if (!items.transition(id, ItemStatus.ACTIVE, to, outcome, now)) {
            throw new InvalidStateException("Item is already " + item.status());
        }
        events.append(id, ownerUid, type, to == ItemStatus.RESOLVED ? "Marked as resolved" : "Tracking cancelled",
                outcome, "closed", now);
        try {
            if (to == ItemStatus.RESOLVED) {
                scheduler.resolve(id, outcome);
            } else {
                scheduler.cancel(id);
            }
        } catch (FollowUpUnavailableException e) {
            LOG.warn("Item {} closed in the database but the workflow could not be signalled; it will stop itself at "
                    + "its next step: {}", id, e.getMessage());
        }
        return require(ownerUid, id);
    }

    /**
     * Edits an open item. Moving the expected date without giving a plan moves every stage by the same number of days,
     * so the schedule stays relative to the date. A changed date or plan reschedules the running workflow.
     */
    @Transactional
    public ItemDetail edit(String ownerUid, UUID id, EditItem e) {
        WaitingItem item = require(ownerUid, id);
        if (item.status().isTerminal()) {
            throw new InvalidStateException("Item is already " + item.status());
        }
        java.math.BigDecimal amount = e.amount() != null ? e.amount() : item.amount();
        String currency = e.currency() != null ? e.currency() : item.currency();
        if (amount != null && currency == null) {
            throw new IllegalArgumentException("currency is required when amount is given");
        }
        LocalDate expected = e.expectedBy() != null ? e.expectedBy() : item.expectedBy();
        EscalationPlan plan = e.plan() != null ? e.plan()
                : shifted(item.plan(), ChronoUnit.DAYS.between(item.expectedBy(), expected));
        String title = e.title() != null ? e.title().strip() : item.title();
        String counterparty = e.counterparty() != null ? e.counterparty().strip() : item.counterparty();
        String email = e.counterpartyEmail() != null ? e.counterpartyEmail() : item.counterpartyEmail();

        List<String> changed = new java.util.ArrayList<>();
        if (!title.equals(item.title())) changed.add("title");
        if (!counterparty.equals(item.counterparty())) changed.add("counterparty");
        if (!java.util.Objects.equals(email, item.counterpartyEmail())) changed.add("counterparty email");
        if (!java.util.Objects.equals(amount, item.amount()) || !java.util.Objects.equals(currency, item.currency())) {
            changed.add("amount");
        }
        if (!expected.equals(item.expectedBy())) changed.add("expected date");
        if (!plan.equals(item.plan())) changed.add("schedule");
        if (changed.isEmpty()) {
            return detailOf(item);
        }

        OffsetDateTime now = OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS); // what PostgreSQL stores
        WaitingItem updated = new WaitingItem(item.id(), item.ownerUid(), title, counterparty, email, item.category(),
                amount, currency, expected, item.status(), item.outcome(), item.replyToken(), item.workflowId(), plan,
                item.createdAt(), now, item.closedAt());
        items.updateDetails(updated, now);
        events.append(id, ownerUid, EventType.EDITED, "Changed: " + String.join(", ", changed), null, null, now);
        if (!plan.equals(item.plan()) || !expected.equals(item.expectedBy())) {
            scheduler.reschedule(id, plan); // failure rolls back the edit
        }
        return detail(require(ownerUid, id), safeState(id));
    }

    private static EscalationPlan shifted(EscalationPlan p, long days) {
        int d = (int) days;
        return new EscalationPlan(p.nudgeAfterDays() + d, p.escalateAfterDays() + d,
                p.hasFinalNotice() ? p.finalNoticeAfterDays() + d : 0, p.expireAfterDays() + d);
    }

    @Transactional
    public ItemDetail snooze(String ownerUid, UUID id, int days) {
        WaitingItem item = require(ownerUid, id);
        if (item.status().isTerminal()) {
            throw new InvalidStateException("Item is already " + item.status());
        }
        OffsetDateTime now = OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS); // what PostgreSQL stores
        events.append(id, ownerUid, EventType.SNOOZED, "Follow-ups postponed by " + Plurals.days(days), null, null, now);
        items.touch(id, now);
        scheduler.snooze(id, days); // failure rolls back the event
        return detail(require(ownerUid, id), safeState(id));
    }

    public List<TimelineEvent> timeline(String ownerUid, UUID id) {
        require(ownerUid, id);
        return events.timeline(id, ownerUid);
    }

    public Letter draft(String ownerUid, UUID id, Tone tone) {
        return letters.draft(tone, require(ownerUid, id));
    }

    private WaitingItem require(String ownerUid, UUID id) {
        return items.findByIdAndOwner(id, ownerUid).orElseThrow(ItemNotFoundException::new);
    }

    private Optional<FollowUpState> safeState(UUID id) {
        try {
            return scheduler.state(id);
        } catch (RuntimeException e) {
            LOG.debug("Could not query follow-up state for {}: {}", id, e.toString());
            return Optional.empty();
        }
    }
}
