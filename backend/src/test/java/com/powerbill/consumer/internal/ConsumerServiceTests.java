package com.powerbill.consumer.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import com.powerbill.audit.AuditAction;
import com.powerbill.common.RequestContext;
import com.powerbill.consumer.MeterDirectory;
import com.powerbill.identity.CustomerIdentity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;

/** Registration, search filters, optimistic-lock conflicts, meter rules and auto-pay rules of the consumer service. */
@ExtendWith(MockitoExtension.class)
class ConsumerServiceTests {
    private static final RequestContext REQUEST = new RequestContext("consumer-test", "127.0.0.1", "JUnit");
    private static final ConsumerService.Actor STAFF = new ConsumerService.Actor(UUID.randomUUID(), "BILLING_OFFICER");
    private static final ConsumerRequests.Premise PREMISE = new ConsumerRequests.Premise("Home", "12 MG Road", "Pune",
            "Maharashtra", "411001", "PUNE-WEST", null, null);
    private static final ConsumerRequests.Registration REGISTRATION = new ConsumerRequests.Registration(
            " Ananya@Example.test ", "a-long-password-1", " Ananya Kulkarni ", "9876543210", PREMISE);

    @Mock ConsumerStore store;
    @Mock CustomerIdentity identity;
    @Mock ApplicationEventPublisher events;
    ConsumerService consumers;

    @BeforeEach
    void setUp() {
        consumers = new ConsumerService(store, identity, events);
    }

    @Test
    void selfRegistrationForAnExistingEmailCreatesNothing() {
        when(identity.registerCustomer(REGISTRATION.email(), REGISTRATION.password(), REGISTRATION.fullName(),
                REGISTRATION.mobileNumber(), REQUEST)).thenReturn(Optional.empty());

        consumers.registerSelf(REGISTRATION, REQUEST);

        verifyNoInteractions(store, events);
    }

    @Test
    void selfRegistrationCreatesAResidentialAccountWithADomesticMeter() {
        UUID userId = UUID.randomUUID();
        when(identity.registerCustomer(any(), any(), any(), any(), eq(REQUEST))).thenReturn(Optional.of(userId));
        when(store.account(any())).thenReturn(Optional.of(account(UUID.randomUUID(), "ACTIVE")));

        consumers.registerSelf(REGISTRATION, REQUEST);

        verify(store).insertAccount(any(), eq(userId), startsWith("PB-"), eq("Ananya Kulkarni"), eq("RESIDENTIAL"),
                eq("ananya@example.test"), eq("9876543210"));
        verify(store).insertPremise(any(), any(), eq(PREMISE));
        verify(store).insertMeter(any(), any(), startsWith("M-"), eq("DOMESTIC"), eq(BigDecimal.valueOf(3)),
                eq(false), isNull());
        var audit = audited();
        assertThat(audit.action()).isEqualTo("CONSUMER_CREATED");
        assertThat(audit.actorId()).isEqualTo(userId);
    }

    @Test
    void staffRegistrationUsesTheAccountTypeAsTheConnectionType() {
        UUID userId = UUID.randomUUID();
        var created = account(UUID.randomUUID(), "ACTIVE");
        when(identity.provisionCustomer(any(), any(), any(), any(), eq(REQUEST))).thenReturn(userId);
        when(store.account(any())).thenReturn(Optional.of(created));
        when(store.premises(created.id())).thenReturn(List.of());
        when(store.meters(created.id())).thenReturn(List.of());

        var details = consumers.register(REGISTRATION, "COMMERCIAL", STAFF, REQUEST);

        assertThat(details.account()).isEqualTo(created);
        verify(store).insertMeter(any(), any(), anyString(), eq("COMMERCIAL"), any(), eq(false), isNull());
        assertThat(audited().actorId()).isEqualTo(STAFF.id());
    }

    @Test
    void searchRejectsInvalidPagingAndUnknownFilters() {
        Object[][] invalid = {
                {"", null, null, -1, 20}, {"", null, null, 0, 0}, {"", null, null, 0, 101},
                {"x".repeat(255), null, null, 0, 20}, {"", "DOMESTIC", null, 0, 20}, {"", null, "CLOSED", 0, 20}};
        for (Object[] filter : invalid) {
            assertThatThrownBy(() -> consumers.search((String) filter[0], (String) filter[1], (String) filter[2],
                    (int) filter[3], (int) filter[4]))
                    .isInstanceOfSatisfying(ResponseStatusException.class,
                            error -> assertThat(error.getReason()).isEqualTo("Invalid consumer filters or paging."));
        }
        verifyNoInteractions(store);
    }

    @Test
    void searchNormalisesTheQueryAndPassesValidFiltersThrough() {
        var page = new ConsumerStore.Page(List.of(), 2, 50, 0);
        when(store.search("ananya", "COMMERCIAL", "SUSPENDED", 2, 50)).thenReturn(page);
        when(store.search("", null, null, 0, 100)).thenReturn(page);

        assertThat(consumers.search("  Ananya ", "COMMERCIAL", "SUSPENDED", 2, 50)).isSameAs(page);
        assertThat(consumers.search("", null, null, 0, 100)).isSameAs(page);
    }

    @Test
    void updatingAStaleProfileIsAConflict() {
        var current = account(UUID.randomUUID(), "ACTIVE");
        var input = new ConsumerRequests.Update(" New@Example.test ", "9123456789", new BigDecimal("2500"), 4L);
        when(store.update(current.id(), "new@example.test", "9123456789", new BigDecimal("2500"), 4L))
                .thenReturn(false);

        assertThatThrownBy(() -> consumers.update(current, input, STAFF, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verifyNoInteractions(events);
    }

    @Test
    void updatingAProfileAuditsAndReturnsTheFreshAccount() {
        var current = account(UUID.randomUUID(), "ACTIVE");
        var input = new ConsumerRequests.Update("new@example.test", "9123456789", null, 4L);
        when(store.update(current.id(), "new@example.test", "9123456789", null, 4L)).thenReturn(true);
        when(store.account(current.id())).thenReturn(Optional.of(current));

        assertThat(consumers.update(current, input, STAFF, REQUEST)).isEqualTo(current);
        assertThat(audited().action()).isEqualTo("CONSUMER_PROFILE_UPDATED");
    }

    @Test
    void changingTheStatusOfAMissingOrStaleAccountFails() {
        UUID missing = UUID.randomUUID();
        when(store.account(missing)).thenReturn(Optional.empty());
        var stale = account(UUID.randomUUID(), "ACTIVE");
        when(store.account(stale.id())).thenReturn(Optional.of(stale));
        when(store.status(stale.id(), "SUSPENDED", 1L)).thenReturn(false);
        var input = new ConsumerRequests.StatusChange("SUSPENDED", 1L);

        assertThatThrownBy(() -> consumers.changeStatus(missing, input, STAFF, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> consumers.changeStatus(stale.id(), input, STAFF, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verifyNoInteractions(events);
    }

    @Test
    void changingTheStatusAuditsTheTransition() {
        var current = account(UUID.randomUUID(), "ACTIVE");
        when(store.account(current.id())).thenReturn(Optional.of(current));
        when(store.status(current.id(), "DISCONNECTED", 1L)).thenReturn(true);

        consumers.changeStatus(current.id(), new ConsumerRequests.StatusChange("DISCONNECTED", 1L), STAFF, REQUEST);

        var audit = audited();
        assertThat(audit.action()).isEqualTo("CONSUMER_STATUS_CHANGED");
        assertThat(audit.changes()).containsEntry("from", "ACTIVE").containsEntry("to", "DISCONNECTED");
    }

    @Test
    void addingAPremiseReturnsTheStoredPremise() {
        var current = account(UUID.randomUUID(), "ACTIVE");
        var inserted = new AtomicReference<UUID>();
        doAnswer(call -> {
            inserted.set(call.getArgument(0));
            return null;
        }).when(store).insertPremise(any(), eq(current.id()), eq(PREMISE));
        when(store.premises(current.id())).thenAnswer(call -> List.of(premise(UUID.randomUUID()),
                premise(inserted.get())));

        assertThat(consumers.addPremise(current, PREMISE, STAFF, REQUEST).id()).isEqualTo(inserted.get());
        assertThat(audited().action()).isEqualTo("PREMISE_CREATED");
    }

    @Test
    void aMeterNeedsAnExistingAccountAndOneOfItsPremises() {
        UUID missing = UUID.randomUUID();
        when(store.account(missing)).thenReturn(Optional.empty());
        var current = account(UUID.randomUUID(), "ACTIVE");
        UUID foreignPremise = UUID.randomUUID();
        when(store.account(current.id())).thenReturn(Optional.of(current));
        when(store.accountHasPremise(current.id(), foreignPremise)).thenReturn(false);
        var input = meter(foreignPremise, false, null);

        assertThatThrownBy(() -> consumers.addMeter(missing, input, STAFF, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> consumers.addMeter(current.id(), input, STAFF, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void solarCapacityIsRequiredExactlyWhenNetMeteringIsOn() {
        var current = account(UUID.randomUUID(), "ACTIVE");
        UUID premise = UUID.randomUUID();
        when(store.account(current.id())).thenReturn(Optional.of(current));
        when(store.accountHasPremise(current.id(), premise)).thenReturn(true);

        for (var input : List.of(meter(premise, true, null), meter(premise, false, new BigDecimal("2.5")))) {
            assertThatThrownBy(() -> consumers.addMeter(current.id(), input, STAFF, REQUEST))
                    .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getReason())
                            .isEqualTo("Supply solar capacity only when solar net metering is enabled."));
        }
        verify(store, never()).insertMeter(any(), any(), any(), any(), any(), eq(true), any());
    }

    @Test
    void aSolarMeterIsStoredAndReturned() {
        var current = account(UUID.randomUUID(), "ACTIVE");
        UUID premise = UUID.randomUUID();
        when(store.account(current.id())).thenReturn(Optional.of(current));
        when(store.accountHasPremise(current.id(), premise)).thenReturn(true);
        var inserted = new AtomicReference<UUID>();
        doAnswer(call -> {
            inserted.set(call.getArgument(0));
            return null;
        }).when(store).insertMeter(any(), eq(premise), startsWith("M-"), eq("DOMESTIC"), eq(new BigDecimal("5")),
                eq(true), eq(new BigDecimal("2.5")));
        when(store.meters(current.id())).thenAnswer(call -> List.of(storedMeter(UUID.randomUUID(), premise),
                storedMeter(inserted.get(), premise)));

        var meter = consumers.addMeter(current.id(), meter(premise, true, new BigDecimal("2.5")), STAFF, REQUEST);

        assertThat(meter.id()).isEqualTo(inserted.get());
        assertThat(audited().action()).isEqualTo("METER_CREATED");
    }

    @Test
    void autoPayCannotBeTurnedOnForAnInactiveAccount() {
        var suspended = account(UUID.randomUUID(), "SUSPENDED");
        when(store.autoPay(suspended.id(), true, 2L)).thenReturn(false);
        when(store.account(suspended.id())).thenReturn(Optional.of(suspended));

        assertThatThrownBy(() -> consumers.autoPay(suspended, new ConsumerRequests.AutoPay(true, 2L), STAFF, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getReason())
                        .isEqualTo("Auto-pay can only be turned on while the account is active."));
    }

    @Test
    void aStaleAutoPayChangeIsAConflictWhetherTurningItOnOrOff() {
        var active = account(UUID.randomUUID(), "ACTIVE");
        when(store.autoPay(active.id(), true, 2L)).thenReturn(false);
        when(store.autoPay(active.id(), false, 2L)).thenReturn(false);
        when(store.account(active.id())).thenReturn(Optional.of(active));
        var suspended = account(UUID.randomUUID(), "SUSPENDED");
        when(store.autoPay(suspended.id(), false, 2L)).thenReturn(false);
        when(store.account(suspended.id())).thenReturn(Optional.of(suspended));

        for (var change : List.of(new Object[] {active, true}, new Object[] {active, false},
                new Object[] {suspended, false})) {
            assertThatThrownBy(() -> consumers.autoPay((ConsumerStore.Account) change[0],
                    new ConsumerRequests.AutoPay((Boolean) change[1], 2L), STAFF, REQUEST))
                    .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getReason())
                            .isEqualTo("The account changed. Reload it and try again."));
        }
        verifyNoInteractions(events);
    }

    @Test
    void turningOnAutoPayAuditsTheChange() {
        var active = account(UUID.randomUUID(), "ACTIVE");
        when(store.autoPay(active.id(), true, 0L)).thenReturn(true);
        when(store.account(active.id())).thenReturn(Optional.of(active));

        assertThat(consumers.autoPay(active, new ConsumerRequests.AutoPay(true, 0L), STAFF, REQUEST)).isEqualTo(active);
        assertThat(audited().changes()).containsEntry("enabled", true);
    }

    @Test
    void lookupsOfMissingMetersAccountsAndServicePointsAreNotFound() {
        UUID id = UUID.randomUUID();
        when(store.meterForUser(id, id)).thenReturn(Optional.empty());
        when(store.meter(id)).thenReturn(Optional.empty());
        when(store.servicePoint(id)).thenReturn(Optional.empty());
        when(store.forUser(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> consumers.customerMeter(id, id)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> consumers.meter(id)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> consumers.servicePoint(id)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> consumers.self(id)).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void theAccountDirectoryViewCopiesTheAccountFields() {
        var current = account(UUID.randomUUID(), "ACTIVE");
        when(store.forUser(current.userId())).thenReturn(Optional.of(current));
        when(store.account(current.id())).thenReturn(Optional.of(current));

        var view = consumers.accountForUser(current.userId()).orElseThrow();

        assertThat(view.consumerNumber()).isEqualTo(current.consumerNumber());
        assertThat(view.monthlyBudgetInr()).isEqualTo(current.monthlyBudgetInr());
        assertThat(consumers.findAccount(current.id())).contains(view);
    }

    @Test
    void anActorIsReadFromTheTokenSubjectAndRoleClaim() {
        UUID id = UUID.randomUUID();
        Jwt jwt = Jwt.withTokenValue("token").header("alg", "HS256").subject(id.toString())
                .claim("role", "SUPPORT_AGENT").build();

        assertThat(ConsumerService.Actor.from(jwt)).isEqualTo(new ConsumerService.Actor(id, "SUPPORT_AGENT"));
    }

    private AuditAction audited() {
        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(events).publishEvent(event.capture());
        return (AuditAction) event.getValue();
    }

    private static ConsumerRequests.NewMeter meter(UUID premise, boolean solar, BigDecimal capacity) {
        return new ConsumerRequests.NewMeter(premise, "DOMESTIC", new BigDecimal("5"), solar, capacity);
    }

    private static ConsumerStore.Account account(UUID id, String status) {
        return new ConsumerStore.Account(id, UUID.randomUUID(), "PB-TEST-0001", "Ananya Kulkarni", "RESIDENTIAL",
                "ananya@example.test", "9876543210", status, false, new BigDecimal("3000"),
                OffsetDateTime.parse("2026-01-15T10:00:00Z"), 2);
    }

    private static ConsumerStore.Premise premise(UUID id) {
        return new ConsumerStore.Premise(id, "Home", "12 MG Road", "Pune", "Maharashtra", "411001", "PUNE-WEST",
                null, null);
    }

    private static MeterDirectory.Meter storedMeter(UUID id, UUID premise) {
        return new MeterDirectory.Meter(id, premise, "M-TEST", "DOMESTIC", new BigDecimal("5"), true,
                new BigDecimal("2.5"), null, "ACTIVE", OffsetDateTime.parse("2026-01-15T10:00:00Z"), 0);
    }
}
