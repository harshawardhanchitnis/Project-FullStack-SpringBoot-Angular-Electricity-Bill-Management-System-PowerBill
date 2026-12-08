package com.powerbill.support.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.powerbill.audit.AuditAction;
import com.powerbill.billing.BillingLedger;
import com.powerbill.common.RequestContext;
import com.powerbill.consumer.AccountDirectory;
import com.powerbill.identity.StaffDirectory;
import com.powerbill.support.SupportDirectory;
import com.powerbill.support.SupportEvents;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Complaint intake, customer replies and ratings, the staff workflow with its status rules, and outage declarations.
 * The store is mocked, so each test checks what the service asks it to write and which events it announces.
 */
class SupportServiceTests {
    private static final RequestContext REQUEST = new RequestContext("test", "127.0.0.1", "junit");
    private static final OffsetDateTime CREATED = OffsetDateTime.parse("2026-06-01T04:30:00Z");
    private static final String TICKET = "TKT-TEST0001";

    private final SupportStore store = mock(SupportStore.class);
    private final AccountDirectory accounts = mock(AccountDirectory.class);
    private final BillingLedger billing = mock(BillingLedger.class);
    private final StaffDirectory staff = mock(StaffDirectory.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final SupportService support = new SupportService(store, accounts, billing, staff, events);
    private final AccountDirectory.Account account = new AccountDirectory.Account(UUID.randomUUID(),
            UUID.randomUUID(), "PB-SUP-01", "Meera Iyer", "RESIDENTIAL", "meera@example.test", "9123456780", "ACTIVE",
            null);
    private final UUID actor = UUID.randomUUID();
    private final UUID id = UUID.randomUUID();

    // ----- Priorities -----

    @Test
    void theDefaultPriorityFollowsTheComplaintType() {
        assertThat(SupportService.defaultPriority("POWER_OUTAGE")).isEqualTo("CRITICAL");
        assertThat(SupportService.defaultPriority("VOLTAGE_FLUCTUATION")).isEqualTo("HIGH");
        assertThat(SupportService.defaultPriority("METER_FAULT")).isEqualTo("HIGH");
        assertThat(SupportService.defaultPriority("BILLING")).isEqualTo("MEDIUM");
        assertThat(SupportService.defaultPriority("SOLAR_NET_METERING")).isEqualTo("MEDIUM");
        assertThat(SupportService.defaultPriority("CONNECTION")).isEqualTo("MEDIUM");
        assertThat(SupportService.defaultPriority("TECHNICAL")).isEqualTo("LOW");
        assertThat(SupportService.defaultPriority("OTHER")).isEqualTo("LOW");
    }

    // ----- Intake -----

    @Test
    void createRegistersAnOpenComplaintWithItsPrioritySlaAndTheAccountMobileAsContact() {
        when(store.complaint(any(), eq(false))).thenAnswer(call -> Optional.of(complaint(call.getArgument(0), "OPEN")));
        var input = new SupportController.NewComplaint("POWER_OUTAGE", "  No power since morning  ",
                "  The whole street is dark since 7 am.  ", null, null, null);

        support.create(account, actor, input, CREATED.toInstant(), REQUEST);

        var inserted = ArgumentCaptor.forClass(SupportStore.Complaint.class);
        verify(store).insert(inserted.capture());
        var complaint = inserted.getValue();
        assertThat(complaint.priority()).isEqualTo("CRITICAL");
        assertThat(complaint.status()).isEqualTo("OPEN");
        assertThat(complaint.subject()).isEqualTo("No power since morning");
        assertThat(complaint.description()).isEqualTo("The whole street is dark since 7 am.");
        assertThat(complaint.contactNumber()).isEqualTo("9123456780");
        assertThat(complaint.slaDueAt()).isEqualTo(CREATED.plusHours(4));
        assertThat(complaint.ticketNumber()).matches("TKT-[0-9A-F]{8}");
        verify(store).history(complaint.id(), null, "OPEN", actor);
        var update = only(SupportEvents.ComplaintUpdated.class);
        assertThat(update.status()).isEqualTo("OPEN");
        assertThat(update.notifyCustomer()).isTrue();
        assertThat(update.customerUserId()).isEqualTo(account.userId());
        assertThat(only(AuditAction.class).action()).isEqualTo("COMPLAINT_CREATED");
        verifyNoInteractions(billing);
    }

    @Test
    void createKeepsTheCustomersContactNumberAndAcceptsTheirOwnMeterAndBill() {
        UUID meter = UUID.randomUUID();
        UUID bill = UUID.randomUUID();
        when(accounts.servicePoints(account.id())).thenReturn(List.of(point(UUID.randomUUID()), point(meter)));
        when(billing.header(bill)).thenReturn(Optional.of(header(bill, account.id())));
        when(store.complaint(any(), eq(false))).thenAnswer(call -> Optional.of(complaint(call.getArgument(0), "OPEN")));

        support.create(account, actor, new SupportController.NewComplaint("BILLING", "Bill too high",
                "The May bill is double the April bill.", "9876501234", meter, bill), CREATED.toInstant(), REQUEST);

        var inserted = ArgumentCaptor.forClass(SupportStore.Complaint.class);
        verify(store).insert(inserted.capture());
        assertThat(inserted.getValue().contactNumber()).isEqualTo("9876501234");
        assertThat(inserted.getValue().meterId()).isEqualTo(meter);
        assertThat(inserted.getValue().billId()).isEqualTo(bill);
        assertThat(inserted.getValue().priority()).isEqualTo("MEDIUM");
        assertThat(inserted.getValue().slaDueAt()).isEqualTo(CREATED.plusHours(48));
    }

    @Test
    void createRefusesAMeterThatIsNotOnTheAccount() {
        when(accounts.servicePoints(account.id())).thenReturn(List.of(point(UUID.randomUUID())));

        assertStatus(() -> support.create(account, actor, new SupportController.NewComplaint("METER_FAULT",
                "Meter blank", "The display stays blank all day.", null, UUID.randomUUID(), null),
                CREATED.toInstant(), REQUEST), HttpStatus.NOT_FOUND, "The selected meter was not found.");
        verify(store, never()).insert(any());
    }

    @Test
    void createRefusesABillOfAnotherAccountAndABillThatDoesNotExist() {
        UUID foreign = UUID.randomUUID();
        UUID missing = UUID.randomUUID();
        when(billing.header(foreign)).thenReturn(Optional.of(header(foreign, UUID.randomUUID())));
        when(billing.header(missing)).thenReturn(Optional.empty());

        for (UUID bill : List.of(foreign, missing)) {
            assertStatus(() -> support.create(account, actor, new SupportController.NewComplaint("BILLING",
                    "Wrong bill", "This bill shows the wrong reading.", null, null, bill), CREATED.toInstant(),
                    REQUEST), HttpStatus.NOT_FOUND, "The selected bill was not found.");
        }
        verify(store, never()).insert(any());
    }

    @Test
    void ownedHidesAnotherAccountsComplaintAndFindAnswers404ForAnUnknownOne() {
        UUID foreign = UUID.randomUUID();
        when(store.complaint(id, false)).thenReturn(Optional.of(complaint(id, "OPEN")));
        when(store.complaint(foreign, false)).thenReturn(Optional.of(complaint(foreign, "OPEN", UUID.randomUUID())));

        assertThat(support.owned(account.id(), id).id()).isEqualTo(id);
        assertThat(support.find(id).id()).isEqualTo(id);
        assertStatus(() -> support.owned(account.id(), foreign), HttpStatus.NOT_FOUND, "Complaint was not found.");
        assertStatus(() -> support.find(UUID.randomUUID()), HttpStatus.NOT_FOUND, "Complaint was not found.");
    }

    // ----- Customer replies and ratings -----

    @Test
    void aCustomerReplyReopensAResolvedComplaintAndAlertsTheAgent() {
        UUID agent = UUID.randomUUID();
        when(store.complaint(id, true)).thenReturn(Optional.of(complaint(id, "RESOLVED", agent, "Fuse replaced.", 3)));

        support.customerComment(account, actor, id, "  Still no power.  ", REQUEST);

        verify(store).comment(id, actor, "CUSTOMER", false, "Still no power.");
        verify(store).reopen(id);
        verify(store).history(id, "RESOLVED", "IN_PROGRESS", actor);
        var update = only(SupportEvents.ComplaintUpdated.class);
        assertThat(update.status()).isEqualTo("IN_PROGRESS");
        assertThat(update.assignedAgentId()).isEqualTo(agent);
        assertThat(update.notifyCustomer()).isFalse();
        assertThat(update.notifyAgent()).isTrue();
    }

    @Test
    void aCustomerReplyOnAnOpenComplaintKeepsItsStatus() {
        when(store.complaint(id, true)).thenReturn(Optional.of(complaint(id, "OPEN")));

        support.customerComment(account, actor, id, "Adding a photo of the meter.", REQUEST);

        verify(store, never()).reopen(any());
        verify(store, never()).history(any(), any(), any(), any());
        assertThat(only(SupportEvents.ComplaintUpdated.class).status()).isEqualTo("OPEN");
    }

    @Test
    void closedComplaintsTakeNoNewCustomerMessages() {
        when(store.complaint(id, true)).thenReturn(Optional.of(complaint(id, "CLOSED")));

        assertStatus(() -> support.customerComment(account, actor, id, "Hello?", REQUEST), HttpStatus.CONFLICT,
                "Closed complaints cannot receive new messages.");
        verify(store, never()).comment(any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void customersCannotReplyToOrRateAnotherAccountsComplaint() {
        when(store.complaint(id, true)).thenReturn(Optional.of(complaint(id, "RESOLVED", UUID.randomUUID())));

        assertStatus(() -> support.customerComment(account, actor, id, "Hello?", REQUEST), HttpStatus.NOT_FOUND,
                "Complaint was not found.");
        assertStatus(() -> support.rate(account, actor, id, 5, null, REQUEST), HttpStatus.NOT_FOUND,
                "Complaint was not found.");
    }

    @Test
    void ratingClosesAResolvedComplaintAndTrimsTheFeedback() {
        when(store.complaint(id, true)).thenReturn(Optional.of(complaint(id, "RESOLVED")));

        support.rate(account, actor, id, 5, "  Quick fix, thanks.  ", REQUEST);

        verify(store).csat(id, 5, "Quick fix, thanks.");
        verify(store).history(id, "RESOLVED", "CLOSED", actor);
        assertThat(only(AuditAction.class).action()).isEqualTo("COMPLAINT_RATED");
    }

    @Test
    void ratingWithoutFeedbackStoresNoFeedback() {
        when(store.complaint(id, true)).thenReturn(Optional.of(complaint(id, "RESOLVED")));

        support.rate(account, actor, id, 3, null, REQUEST);

        verify(store).csat(id, 3, null);
    }

    @Test
    void onlyResolvedComplaintsCanBeRated() {
        when(store.complaint(id, true)).thenReturn(Optional.of(complaint(id, "IN_PROGRESS")));

        assertStatus(() -> support.rate(account, actor, id, 4, "Fine", REQUEST), HttpStatus.CONFLICT,
                "Rate the complaint after it is resolved.");
        verify(store, never()).csat(any(), anyInt(), any());
    }

    // ----- Staff workflow -----

    @Test
    void aStaleVersionIsRefusedBeforeAnythingChanges() {
        when(store.complaint(id, true)).thenReturn(Optional.of(complaint(id, "OPEN", null, null, 4)));

        assertStatus(() -> support.staffUpdate(id, update(null, null, false, null, null, 3), actor, "SUPPORT_AGENT",
                REQUEST), HttpStatus.CONFLICT, "The complaint changed. Reload it and try again.");
        verify(store, never()).update(any(), anyLong(), any(), any(), any(), any(), any());
    }

    @Test
    void staffCannotUpdateAnUnknownComplaint() {
        assertStatus(() -> support.staffUpdate(id, update("IN_PROGRESS", null, false, null, null, 0), actor,
                "SUPPORT_AGENT", REQUEST), HttpStatus.NOT_FOUND, "Complaint was not found.");
    }

    @Test
    void assigningAnActiveAgentMovesAnOpenComplaintToAssigned() {
        UUID agent = UUID.randomUUID();
        when(staff.staffMember(agent)).thenReturn(Optional.of(member(agent, "SUPPORT_AGENT", "ACTIVE")));
        prepareUpdate(complaint(id, "OPEN", null, null, 2), true);

        support.staffUpdate(id, update(null, agent, false, null, null, 2), actor, "SUPPORT_AGENT", REQUEST);

        verify(store).update(id, 2L, "ASSIGNED", agent, "MEDIUM", CREATED.toInstant().plus(Duration.ofHours(48)),
                null);
        verify(store).history(id, "OPEN", "ASSIGNED", actor);
        var update = only(SupportEvents.ComplaintUpdated.class);
        assertThat(update.summary()).isEqualTo("Complaint " + TICKET + " is now assigned.");
        assertThat(update.notifyCustomer()).isTrue();
        assertThat(update.notifyAgent()).isTrue();
        assertThat(update.assignedAgentId()).isEqualTo(agent);
    }

    @Test
    void aFieldEngineerOrAdminCanAlsoBeAssigned() {
        UUID engineer = UUID.randomUUID();
        UUID admin = UUID.randomUUID();
        when(staff.staffMember(engineer)).thenReturn(Optional.of(member(engineer, "FIELD_ENGINEER", "ACTIVE")));
        when(staff.staffMember(admin)).thenReturn(Optional.of(member(admin, "SUPER_ADMIN", "ACTIVE")));
        prepareUpdate(complaint(id, "IN_PROGRESS", UUID.randomUUID(), null, 1), true);

        support.staffUpdate(id, update(null, engineer, false, null, null, 1), actor, "SUPPORT_AGENT", REQUEST);
        support.staffUpdate(id, update(null, admin, false, null, null, 1), actor, "SUPPORT_AGENT", REQUEST);

        verify(store).update(eq(id), eq(1L), eq("IN_PROGRESS"), eq(engineer), eq("MEDIUM"), any(), any());
        verify(store).update(eq(id), eq(1L), eq("IN_PROGRESS"), eq(admin), eq("MEDIUM"), any(), any());
    }

    @Test
    void onlyActiveSupportStaffCanBeAssigned() {
        UUID unknown = UUID.randomUUID();
        UUID disabled = UUID.randomUUID();
        UUID officer = UUID.randomUUID();
        when(staff.staffMember(unknown)).thenReturn(Optional.empty());
        when(staff.staffMember(disabled)).thenReturn(Optional.of(member(disabled, "SUPPORT_AGENT", "DISABLED")));
        when(staff.staffMember(officer)).thenReturn(Optional.of(member(officer, "BILLING_OFFICER", "ACTIVE")));
        when(store.complaint(id, true)).thenReturn(Optional.of(complaint(id, "OPEN", null, null, 0)));

        for (UUID agent : List.of(unknown, disabled, officer)) {
            assertStatus(() -> support.staffUpdate(id, update(null, agent, false, null, null, 0), actor,
                    "SUPPORT_AGENT", REQUEST), HttpStatus.BAD_REQUEST, "Assign an active support agent or field engineer.");
        }
        verify(store, never()).update(any(), anyLong(), any(), any(), any(), any(), any());
    }

    @Test
    void unassigningAnAssignedComplaintReturnsItToOpen() {
        prepareUpdate(complaint(id, "ASSIGNED", UUID.randomUUID(), null, 5), true);

        support.staffUpdate(id, update(null, null, true, null, null, 5), actor, "SUPPORT_AGENT", REQUEST);

        verify(store).update(id, 5L, "OPEN", null, "MEDIUM", CREATED.toInstant().plus(Duration.ofHours(48)), null);
        verify(store).history(id, "ASSIGNED", "OPEN", actor);
        var update = only(SupportEvents.ComplaintUpdated.class);
        assertThat(update.assignedAgentId()).isNull();
        assertThat(update.notifyAgent()).isFalse();
        assertThat(update.summary()).isEqualTo("Complaint " + TICKET + " is now open.");
        verifyNoInteractions(staff);
    }

    @Test
    void keepingTheCurrentAgentSkipsTheStaffLookupAndAPriorityChangeIsAPlainUpdate() {
        UUID agent = UUID.randomUUID();
        prepareUpdate(complaint(id, "IN_PROGRESS", agent, null, 7), true);

        support.staffUpdate(id, update(null, agent, false, "HIGH", null, 7), actor, "SUPPORT_AGENT", REQUEST);

        verify(store).update(id, 7L, "IN_PROGRESS", agent, "HIGH", CREATED.toInstant().plus(Duration.ofHours(24)),
                null);
        verify(store, never()).history(any(), any(), any(), any());
        var update = only(SupportEvents.ComplaintUpdated.class);
        assertThat(update.summary()).isEqualTo("Complaint " + TICKET + " was updated.");
        assertThat(update.notifyCustomer()).isFalse();
        assertThat(update.notifyAgent()).isFalse();
        verifyNoInteractions(staff);
    }

    @Test
    void anUnassignedOpenComplaintStaysOpenOnAPlainEdit() {
        prepareUpdate(complaint(id, "OPEN", null, null, 0), true);

        support.staffUpdate(id, update(null, null, false, "LOW", null, 0), actor, "SUPPORT_AGENT", REQUEST);

        verify(store).update(id, 0L, "OPEN", null, "LOW", CREATED.toInstant().plus(Duration.ofHours(72)), null);
    }

    @Test
    void aComplaintCannotLeaveTheClosedState() {
        when(store.complaint(id, true)).thenReturn(Optional.of(complaint(id, "CLOSED", null, "Done.", 9)));

        assertStatus(() -> support.staffUpdate(id, update("IN_PROGRESS", null, false, null, null, 9), actor,
                "SUPPORT_AGENT", REQUEST), HttpStatus.CONFLICT, "A complaint cannot move from CLOSED to IN_PROGRESS.");
    }

    @Test
    void anInProgressComplaintCannotJumpBackToOpen() {
        when(store.complaint(id, true)).thenReturn(Optional.of(complaint(id, "IN_PROGRESS", null, null, 1)));

        assertStatus(() -> support.staffUpdate(id, update("OPEN", null, false, null, null, 1), actor,
                "SUPPORT_AGENT", REQUEST), HttpStatus.CONFLICT, "A complaint cannot move from IN_PROGRESS to OPEN.");
    }

    @Test
    void resolvingNeedsAResolutionSummary() {
        when(store.complaint(id, true)).thenReturn(Optional.of(complaint(id, "IN_PROGRESS", null, null, 1)));

        assertStatus(() -> support.staffUpdate(id, update("RESOLVED", null, false, null, "   ", 1), actor,
                "SUPPORT_AGENT", REQUEST), HttpStatus.BAD_REQUEST, "Describe the resolution before resolving.");
        assertStatus(() -> support.staffUpdate(id, update("RESOLVED", null, false, null, null, 1), actor,
                "SUPPORT_AGENT", REQUEST), HttpStatus.BAD_REQUEST, "Describe the resolution before resolving.");
        verify(store, never()).update(any(), anyLong(), any(), any(), any(), any(), any());
    }

    @Test
    void resolvingWithASummaryTellsTheCustomerItWasResolved() {
        UUID agent = UUID.randomUUID();
        prepareUpdate(complaint(id, "IN_PROGRESS", agent, null, 1), true);

        support.staffUpdate(id, update("RESOLVED", null, false, null, "  Replaced the service fuse.  ", 1), actor,
                "FIELD_ENGINEER", REQUEST);

        verify(store).update(id, 1L, "RESOLVED", agent, "MEDIUM", CREATED.toInstant().plus(Duration.ofHours(48)),
                "Replaced the service fuse.");
        verify(store).history(id, "IN_PROGRESS", "RESOLVED", actor);
        var update = only(SupportEvents.ComplaintUpdated.class);
        assertThat(update.summary()).isEqualTo("Complaint " + TICKET + " was resolved.");
        assertThat(update.notifyCustomer()).isTrue();
        assertThat(only(AuditAction.class).actorRole()).isEqualTo("FIELD_ENGINEER");
    }

    @Test
    void reopeningAResolvedComplaintKeepsItsEarlierResolution() {
        prepareUpdate(complaint(id, "RESOLVED", null, "Old fix.", 4), true);

        support.staffUpdate(id, update("IN_PROGRESS", null, false, null, null, 4), actor, "SUPPORT_AGENT", REQUEST);

        verify(store).update(eq(id), eq(4L), eq("IN_PROGRESS"), eq(null), eq("MEDIUM"), any(), eq("Old fix."));
        assertThat(only(SupportEvents.ComplaintUpdated.class).summary())
                .isEqualTo("Complaint " + TICKET + " is now in progress.");
    }

    @Test
    void aConcurrentEditBetweenReadAndWriteIsAConflict() {
        prepareUpdate(complaint(id, "OPEN", null, null, 0), false);

        assertStatus(() -> support.staffUpdate(id, update("IN_PROGRESS", null, false, null, null, 0), actor,
                "SUPPORT_AGENT", REQUEST), HttpStatus.CONFLICT, "The complaint changed. Reload it and try again.");
        verify(store, never()).history(any(), any(), any(), any());
        assertThat(published(SupportEvents.ComplaintUpdated.class)).isEmpty();
    }

    @Test
    void anInternalNoteIsNotAnnouncedToTheCustomer() {
        when(store.complaint(id, true)).thenReturn(Optional.of(complaint(id, "IN_PROGRESS")));

        support.staffComment(id, actor, "SUPPORT_AGENT", true, "  Check the transformer first.  ", REQUEST);

        verify(store).comment(id, actor, "SUPPORT_AGENT", true, "Check the transformer first.");
        assertThat(published(SupportEvents.ComplaintUpdated.class)).isEmpty();
        verify(accounts, never()).findAccount(any());
    }

    @Test
    void aPublicStaffReplyNotifiesTheCustomer() {
        when(store.complaint(id, true)).thenReturn(Optional.of(complaint(id, "IN_PROGRESS")));
        when(accounts.findAccount(account.id())).thenReturn(Optional.of(account));

        support.staffComment(id, actor, "SUPPORT_AGENT", false, "A crew is on the way.", REQUEST);

        var update = only(SupportEvents.ComplaintUpdated.class);
        assertThat(update.summary()).isEqualTo("Support replied on " + TICKET + ".");
        assertThat(update.notifyCustomer()).isTrue();
        assertThat(update.status()).isEqualTo("IN_PROGRESS");
    }

    @Test
    void staffCannotCommentOnAnUnknownComplaint() {
        assertStatus(() -> support.staffComment(id, actor, "SUPPORT_AGENT", false, "Hello", REQUEST),
                HttpStatus.NOT_FOUND, "Complaint was not found.");
    }

    @Test
    void everyNewlyBreachedComplaintRaisesAnSlaEvent() {
        var first = complaint(UUID.randomUUID(), "OPEN");
        var second = complaint(UUID.randomUUID(), "ASSIGNED", account.id(), null, 0, UUID.randomUUID());
        when(store.markBreaches()).thenReturn(List.of(first, second));

        support.flagBreaches();

        assertThat(published(SupportEvents.SlaBreached.class)).extracting(SupportEvents.SlaBreached::complaintId)
                .containsExactly(first.id(), second.id());
    }

    @Test
    void noBreachesRaiseNoEvents() {
        when(store.markBreaches()).thenReturn(List.of());

        support.flagBreaches();

        verifyNoInteractions(events);
    }

    // ----- Outages -----

    @Test
    void declaringAnOutageStoresDistinctSortedPincodesAndAnnouncesIt() {
        Instant eta = Instant.parse("2026-06-01T10:00:00Z");
        when(store.outage(any())).thenAnswer(call -> Optional.of(outage(call.getArgument(0), "INVESTIGATING", eta)));
        var input = new SupportController.NewOutage("  West  ", " Pune ", List.of("411002", "411001", "411002"),
                "  Feeder trip  ", "  Fault on feeder 7.  ", "UNPLANNED", eta);

        var outage = support.declare(input, actor, "FIELD_ENGINEER", REQUEST);

        verify(store).insertOutage(eq(outage.id()), startsWith("OUT-"), eq("West"), eq("Pune"),
                eq(List.of("411001", "411002")), eq("Feeder trip"), eq("Fault on feeder 7."), eq("UNPLANNED"), eq(eta),
                eq(actor));
        var changed = only(SupportEvents.OutageChanged.class);
        assertThat(changed.declared()).isTrue();
        assertThat(changed.estimatedRestorationAt()).isEqualTo(eta);
        assertThat(only(AuditAction.class).action()).isEqualTo("OUTAGE_DECLARED");
    }

    @Test
    void anOutageDeclaredWithoutAnEstimateAnnouncesNone() {
        when(store.outage(any())).thenAnswer(call -> Optional.of(outage(call.getArgument(0), "SCHEDULED", null)));

        support.declare(new SupportController.NewOutage("West", "Pune", List.of("411001"), "Planned work",
                "Line maintenance.", "PLANNED", null), actor, "FIELD_ENGINEER", REQUEST);

        assertThat(only(SupportEvents.OutageChanged.class).estimatedRestorationAt()).isNull();
    }

    @Test
    void anUnknownOutageIs404AndAResolvedOneCannotChange() {
        UUID resolved = UUID.randomUUID();
        when(store.outage(resolved)).thenReturn(Optional.of(outage(resolved, "RESOLVED", null)));
        var input = new SupportController.OutageUpdate("RESTORING", null, null, 0L);

        assertStatus(() -> support.changeOutage(UUID.randomUUID(), input, actor, "FIELD_ENGINEER", REQUEST),
                HttpStatus.NOT_FOUND, "Outage was not found.");
        assertStatus(() -> support.changeOutage(resolved, input, actor, "FIELD_ENGINEER", REQUEST),
                HttpStatus.CONFLICT, "Resolved outages cannot change.");
        verify(store, never()).updateOutage(any(), anyLong(), any(), any(), any());
    }

    @Test
    void anOutageUpdateKeepsTheEarlierRestorationEstimateWhenNoneIsGiven() {
        Instant eta = Instant.parse("2026-06-01T12:00:00Z");
        when(store.outage(id)).thenReturn(Optional.of(outage(id, "INVESTIGATING", eta)));
        when(store.updateOutage(id, 1L, "RESTORING", eta, null)).thenReturn(true);

        support.changeOutage(id, new SupportController.OutageUpdate("RESTORING", null, null, 1L), actor,
                "FIELD_ENGINEER", REQUEST);

        verify(store).updateOutage(id, 1L, "RESTORING", eta, null);
        assertThat(only(SupportEvents.OutageChanged.class).declared()).isFalse();
    }

    @Test
    void anOutageUpdateWithoutAnyEstimateSendsNoneAndTrimsTheDescription() {
        when(store.outage(id)).thenReturn(Optional.of(outage(id, "INVESTIGATING", null)));
        when(store.updateOutage(id, 2L, "CREW_DISPATCHED", null, "Crew on site.")).thenReturn(true);

        support.changeOutage(id, new SupportController.OutageUpdate("CREW_DISPATCHED", null, "  Crew on site.  ", 2L),
                actor, "FIELD_ENGINEER", REQUEST);

        verify(store).updateOutage(id, 2L, "CREW_DISPATCHED", null, "Crew on site.");
    }

    @Test
    void aNewRestorationEstimateReplacesTheOldOne() {
        Instant old = Instant.parse("2026-06-01T12:00:00Z");
        Instant later = Instant.parse("2026-06-01T15:00:00Z");
        when(store.outage(id)).thenReturn(Optional.of(outage(id, "RESTORING", old)));
        when(store.updateOutage(id, 3L, "RESTORING", later, null)).thenReturn(true);

        support.changeOutage(id, new SupportController.OutageUpdate("RESTORING", later, null, 3L), actor,
                "FIELD_ENGINEER", REQUEST);

        verify(store).updateOutage(id, 3L, "RESTORING", later, null);
    }

    @Test
    void aConcurrentOutageEditIsAConflict() {
        when(store.outage(id)).thenReturn(Optional.of(outage(id, "INVESTIGATING", null)));
        when(store.updateOutage(any(), anyLong(), any(), any(), any())).thenReturn(false);

        assertStatus(() -> support.changeOutage(id, new SupportController.OutageUpdate("RESOLVED", null, null, 0L),
                actor, "FIELD_ENGINEER", REQUEST), HttpStatus.CONFLICT, "The outage changed. Reload it and try again.");
        assertThat(published(SupportEvents.OutageChanged.class)).isEmpty();
    }

    // ----- Directory for other modules -----

    @Test
    void theDirectoryViewOfAComplaintCarriesOnlyPublicComments() {
        when(store.complaint(id, false)).thenReturn(Optional.of(complaint(id, "OPEN")));
        when(store.comments(id, false)).thenReturn(List.of(new SupportStore.Comment(UUID.randomUUID(), "CUSTOMER",
                "Meera Iyer", false, "Any update?", CREATED)));

        var context = support.complaint(id).orElseThrow();

        assertThat(context.ticketNumber()).isEqualTo(TICKET);
        assertThat(context.accountId()).isEqualTo(account.id());
        assertThat(context.publicComments()).containsExactly("Any update?");
        assertThat(support.complaint(UUID.randomUUID())).isEmpty();
    }

    @Test
    void theDirectoryPassesCountsOutagesAndStatisticsThrough() {
        Instant eta = Instant.parse("2026-06-01T12:00:00Z");
        var statistics = new SupportDirectory.SlaStatistics(3, 1, 10, new BigDecimal("90.0"), new BigDecimal("5.5"),
                new BigDecimal("4.2"), List.of());
        when(store.openFor(account.id())).thenReturn(2);
        when(store.outages(false, List.of("411001"))).thenReturn(List.of(outage(id, "RESTORING", eta)));
        when(store.statistics()).thenReturn(statistics);

        assertThat(support.openComplaints(account.id())).isEqualTo(2);
        assertThat(support.activeOutages(List.of("411001"))).singleElement().satisfies(outage -> {
            assertThat(outage.id()).isEqualTo(id);
            assertThat(outage.status()).isEqualTo("RESTORING");
            assertThat(outage.affectedPincodes()).containsExactly("411001");
        });
        assertThat(support.slaStatistics()).isSameAs(statistics);
    }

    // ----- Helpers -----

    private void prepareUpdate(SupportStore.Complaint current, boolean saved) {
        when(store.complaint(id, true)).thenReturn(Optional.of(current));
        when(store.complaint(id, false)).thenReturn(Optional.of(current));
        when(store.update(any(), anyLong(), any(), any(), any(), any(), any())).thenReturn(saved);
        when(accounts.findAccount(account.id())).thenReturn(Optional.of(account));
    }

    private static SupportController.StaffUpdate update(String status, UUID agent, boolean unassign, String priority,
            String resolution, long version) {
        return new SupportController.StaffUpdate(status, agent, unassign, priority, resolution, version);
    }

    private SupportStore.Complaint complaint(UUID complaintId, String status) {
        return complaint(complaintId, status, account.id(), null, 0, null);
    }

    private SupportStore.Complaint complaint(UUID complaintId, String status, UUID owner) {
        return complaint(complaintId, status, owner, null, 0, null);
    }

    private SupportStore.Complaint complaint(UUID complaintId, String status, UUID agent, String resolution,
            long version) {
        return complaint(complaintId, status, account.id(), resolution, version, agent);
    }

    private static SupportStore.Complaint complaint(UUID complaintId, String status, UUID owner, String resolution,
            long version, UUID agent) {
        return new SupportStore.Complaint(complaintId, TICKET, owner, null, null, "BILLING", "MEDIUM", status,
                "Bill too high", "The May bill is double the April bill.", "9123456780", agent,
                CREATED.plusHours(48), false, resolution, null, null, null, CREATED, CREATED, version);
    }

    private static SupportStore.Outage outage(UUID outageId, String status, Instant eta) {
        return new SupportStore.Outage(outageId, "OUT-TEST0001", "West", "Pune", List.of("411001"), "Feeder trip",
                "Fault on feeder 7.", "UNPLANNED", status, CREATED,
                eta == null ? null : OffsetDateTime.ofInstant(eta, java.time.ZoneOffset.UTC), null, CREATED, CREATED, 0);
    }

    private static StaffDirectory.StaffMember member(UUID memberId, String role, String status) {
        return new StaffDirectory.StaffMember(memberId, role.toLowerCase() + "@example.test", "Staff Member", role,
                status);
    }

    private AccountDirectory.ServicePoint point(UUID meterId) {
        return new AccountDirectory.ServicePoint(meterId, "M-1", "DOMESTIC", new BigDecimal("5"), false, null,
                "ACTIVE", UUID.randomUUID(), "Home", "1 Road", "Pune", "Maharashtra", "411001", "West", null, account);
    }

    private static BillingLedger.BillHeader header(UUID billId, UUID accountId) {
        return new BillingLedger.BillHeader(billId, "INV-1", accountId, UUID.randomUUID(), YearMonth.of(2026, 5),
                new BigDecimal("300"), BigDecimal.ZERO, new BigDecimal("2400.00"), new BigDecimal("2400.00"), "ISSUED",
                LocalDate.of(2026, 6, 15), BigDecimal.ZERO);
    }

    private <T> List<T> published(Class<T> type) {
        var captor = ArgumentCaptor.forClass(Object.class);
        verify(events, atLeast(0)).publishEvent(captor.capture());
        return captor.getAllValues().stream().filter(type::isInstance).map(type::cast).toList();
    }

    private <T> T only(Class<T> type) {
        var matches = published(type);
        assertThat(matches).hasSize(1);
        return matches.getFirst();
    }

    private static void assertStatus(ThrowingCallable call, HttpStatus status, String reason) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode()).isEqualTo(status);
            assertThat(error.getReason()).isEqualTo(reason);
        });
    }
}
