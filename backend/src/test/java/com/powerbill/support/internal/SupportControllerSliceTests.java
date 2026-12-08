package com.powerbill.support.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.powerbill.common.WebSliceSupport;
import com.powerbill.consumer.AccountDirectory;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Request validation, filter checks, role rules and RFC 7807 problem bodies for the complaint and outage endpoints.
 * The service and store are mocked, so these tests stop at the controller boundary.
 */
@WebMvcTest(SupportController.class)
@Import(WebSliceSupport.class)
class SupportControllerSliceTests {
    private static final UUID USER = UUID.randomUUID();
    private static final AccountDirectory.Account ACCOUNT = new AccountDirectory.Account(UUID.randomUUID(), USER,
            "PB-TEST-02", "Rohan Deshpande", "RESIDENTIAL", "rohan@example.test", "9000000002", "ACTIVE", null);
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-06-01T04:30:00Z");

    @Autowired MockMvc mvc;
    @MockitoBean SupportService support;
    @MockitoBean SupportStore store;
    @MockitoBean AccountDirectory accounts;

    // ----- Customer complaints -----

    @Test
    void anInvalidComplaintAnswersAProblemWithFieldErrors() throws Exception {
        mvc.perform(post("/api/v1/complaints").with(customer()).contentType(MediaType.APPLICATION_JSON)
                        .header("X-Request-Id", "slice-test")
                        .content("{\"complaintType\":\"NOISE\",\"subject\":\"Hi\",\"description\":\"\","
                                + "\"contactNumber\":\"12345\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("One or more fields are invalid."))
                .andExpect(jsonPath("$.fieldErrors.complaintType").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.subject").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.description").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.contactNumber").value(notNullValue()))
                .andExpect(jsonPath("$.correlationId").value("slice-test"));
        verifyNoInteractions(support);
    }

    @Test
    void aValidComplaintAnswers201WithItsPublicDetail() throws Exception {
        var complaint = complaint(UUID.randomUUID());
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        when(support.create(eq(ACCOUNT), eq(USER), any(), any(), any())).thenReturn(complaint);
        when(store.history(complaint.id())).thenReturn(List.of(new SupportStore.StatusChange(null, "OPEN", NOW)));

        mvc.perform(post("/api/v1/complaints").with(customer()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"complaintType\":\"BILLING\",\"subject\":\"Bill too high\","
                                + "\"description\":\"The May bill is double the April bill.\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.complaint.ticketNumber").value("TKT-SLICE001"))
                .andExpect(jsonPath("$.history[0].toStatus").value("OPEN"));
        verify(store).comments(complaint.id(), false);
    }

    @Test
    void aComplaintFromAUserWithoutAConsumerAccountIs404() throws Exception {
        when(accounts.accountForUser(USER)).thenReturn(Optional.empty());

        mvc.perform(post("/api/v1/complaints").with(customer()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"complaintType\":\"OTHER\",\"subject\":\"Question\","
                                + "\"description\":\"How do I read my meter display?\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Consumer account was not found."));
        verifyNoInteractions(support);
    }

    @Test
    void myComplaintsRejectsBadFiltersAndPaging() throws Exception {
        List<Map<String, String>> invalid = List.of(Map.of("status", "WAITING"), Map.of("q", "x".repeat(81)),
                Map.of("page", "-1"), Map.of("size", "0"), Map.of("size", "101"), Map.of("page", "10001"));
        for (var params : invalid) {
            var request = get("/api/v1/complaints").with(customer());
            params.forEach(request::param);
            mvc.perform(request)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail").value("Invalid filters or paging."));
        }
        verifyNoInteractions(store);
    }

    @Test
    void myComplaintsSearchesTheCallersAccountWithANormalisedQuery() throws Exception {
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        when(store.search(ACCOUNT.id(), "OPEN", null, null, null, "meter", 1, 5))
                .thenReturn(new SupportStore.Page(List.of(), 1, 5, 0));

        mvc.perform(get("/api/v1/complaints").param("status", "OPEN").param("q", "  METER ").param("page", "1")
                        .param("size", "5").with(customer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(5));
    }

    @Test
    void aCustomerSeesOnlyPublicCommentsOnTheirComplaint() throws Exception {
        UUID id = UUID.randomUUID();
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        when(support.owned(ACCOUNT.id(), id)).thenReturn(complaint(id));

        mvc.perform(get("/api/v1/complaints/" + id).with(customer())).andExpect(status().isOk());

        verify(store).comments(id, false);
        verify(store, never()).comments(id, true);
    }

    @Test
    void aCustomerReplyIsSavedAndTheDetailReturned() throws Exception {
        UUID id = UUID.randomUUID();
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        when(support.owned(ACCOUNT.id(), id)).thenReturn(complaint(id));

        mvc.perform(post("/api/v1/complaints/" + id + "/comments").with(customer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"Any update?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.complaint.id").value(id.toString()));
        verify(support).customerComment(eq(ACCOUNT), eq(USER), eq(id), eq("Any update?"), any());
    }

    @Test
    void aBlankReplyIsRejected() throws Exception {
        mvc.perform(post("/api/v1/complaints/" + UUID.randomUUID() + "/comments").with(customer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.body").value(notNullValue()));
        verifyNoInteractions(support);
    }

    @Test
    void aRatingOutsideOneToFiveIsRejected() throws Exception {
        mvc.perform(post("/api/v1/complaints/" + UUID.randomUUID() + "/csat").with(customer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"rating\":6}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.rating").value(notNullValue()));
        verifyNoInteractions(support);
    }

    @Test
    void aValidRatingIsPassedOnWithItsFeedback() throws Exception {
        UUID id = UUID.randomUUID();
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        when(support.owned(ACCOUNT.id(), id)).thenReturn(complaint(id));

        mvc.perform(post("/api/v1/complaints/" + id + "/csat").with(customer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"rating\":4,\"feedback\":\"Good\"}"))
                .andExpect(status().isOk());
        verify(support).rate(eq(ACCOUNT), eq(USER), eq(id), eq(4), eq("Good"), any());
    }

    // ----- Outages for everyone -----

    @Test
    void staffSeeEveryActiveOutage() throws Exception {
        when(store.outages(false, null)).thenReturn(List.of(outage()));

        mvc.perform(get("/api/v1/outages/active").with(staff("SUPPORT_AGENT")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].incidentCode").value("OUT-SLICE001"));
        verifyNoInteractions(accounts);
    }

    @Test
    void customersSeeOutagesForTheirOwnPincodes() throws Exception {
        when(accounts.accountForUser(USER)).thenReturn(Optional.of(ACCOUNT));
        when(accounts.pincodes(ACCOUNT.id())).thenReturn(List.of("411001"));
        when(store.outages(false, List.of("411001"))).thenReturn(List.of(outage()));

        mvc.perform(get("/api/v1/outages/active").with(customer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)));
    }

    @Test
    void customersWithoutAnAccountOrPincodesSeeNoOutages() throws Exception {
        when(accounts.accountForUser(USER)).thenReturn(Optional.empty(), Optional.of(ACCOUNT));
        when(accounts.pincodes(ACCOUNT.id())).thenReturn(List.of());

        mvc.perform(get("/api/v1/outages/active").with(customer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/v1/outages/active").with(customer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        verify(store, never()).outages(anyBoolean(), any());
    }

    // ----- Operations -----

    @Test
    void theOpsQueueRejectsAnUnknownPriority() throws Exception {
        mvc.perform(get("/api/v1/ops/complaints").param("priority", "URGENT").with(staff("SUPPORT_AGENT")))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Unknown priority."));
        verifyNoInteractions(store);
    }

    @Test
    void theOpsQueueRejectsAnUnknownStatusAndAnOversizedPage() throws Exception {
        mvc.perform(get("/api/v1/ops/complaints").param("status", "PENDING").with(staff("SUPPORT_AGENT")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Invalid filters or paging."));
        mvc.perform(get("/api/v1/ops/complaints").param("size", "500").with(staff("SUPPORT_AGENT")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Invalid filters or paging."));
        verifyNoInteractions(store);
    }

    @Test
    void theOpsQueuePassesEveryFilterToTheSearch() throws Exception {
        UUID agent = UUID.randomUUID();
        UUID account = UUID.randomUUID();
        when(store.search(account, "ASSIGNED", "HIGH", true, agent, "tkt-1", 0, 20))
                .thenReturn(new SupportStore.Page(List.of(complaint(UUID.randomUUID())), 0, 20, 1));

        mvc.perform(get("/api/v1/ops/complaints").param("status", "ASSIGNED").param("priority", "HIGH")
                        .param("slaBreached", "true").param("assignedTo", agent.toString())
                        .param("accountId", account.toString()).param("q", " TKT-1 ").with(staff("SUPER_ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].ticketNumber").value("TKT-SLICE001"));
    }

    @Test
    void staffReadTheDetailWithInternalComments() throws Exception {
        UUID id = UUID.randomUUID();
        when(support.find(id)).thenReturn(complaint(id));
        when(store.comments(id, true)).thenReturn(List.of(new SupportStore.Comment(UUID.randomUUID(), "SUPPORT_AGENT",
                "Agent", true, "Check the transformer.", NOW)));

        mvc.perform(get("/api/v1/ops/complaints/" + id).with(staff("FIELD_ENGINEER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.comments[0].body").value("Check the transformer."));
        verify(store).comments(id, true);
    }

    @Test
    void aStaffUpdateNeedsAVersionAndAKnownStatus() throws Exception {
        mvc.perform(patch("/api/v1/ops/complaints/" + UUID.randomUUID()).with(staff("SUPPORT_AGENT"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"DONE\",\"priority\":\"P1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.version").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.status").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.priority").value(notNullValue()));
        verifyNoInteractions(support);
    }

    @Test
    void aStaffUpdatePassesTheBodyAndTheCallersRole() throws Exception {
        UUID id = UUID.randomUUID();
        UUID agent = UUID.randomUUID();
        when(support.staffUpdate(eq(id), any(), any(), eq("SUPPORT_AGENT"), any())).thenReturn(complaint(id));

        mvc.perform(patch("/api/v1/ops/complaints/" + id).with(staff("SUPPORT_AGENT"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"IN_PROGRESS\",\"assignedAgentId\":\"" + agent + "\",\"version\":3}"))
                .andExpect(status().isOk());

        var input = ArgumentCaptor.forClass(SupportController.StaffUpdate.class);
        verify(support).staffUpdate(eq(id), input.capture(), any(), eq("SUPPORT_AGENT"), any());
        assertThat(input.getValue())
                .isEqualTo(new SupportController.StaffUpdate("IN_PROGRESS", agent, false, null, null, 3L));
        verify(store).comments(id, true);
    }

    @Test
    void aStaffCommentPassesTheInternalFlag() throws Exception {
        UUID id = UUID.randomUUID();
        when(support.find(id)).thenReturn(complaint(id));

        mvc.perform(post("/api/v1/ops/complaints/" + id + "/comments").with(staff("FIELD_ENGINEER"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"Fuse replaced.\",\"internal\":true}"))
                .andExpect(status().isOk());
        verify(support).staffComment(eq(id), any(), eq("FIELD_ENGINEER"), eq(true), eq("Fuse replaced."), any());
    }

    @Test
    void billingOfficersCanReadTheQueueButNotChangeComplaints() throws Exception {
        when(store.search(any(), any(), any(), any(), any(), anyString(), anyInt(), anyInt()))
                .thenReturn(new SupportStore.Page(List.of(), 0, 20, 0));

        mvc.perform(get("/api/v1/ops/complaints").with(staff("BILLING_OFFICER"))).andExpect(status().isOk());
        String path = "/api/v1/ops/complaints/" + UUID.randomUUID();
        mvc.perform(patch(path).with(staff("BILLING_OFFICER")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Access to this resource is denied."))
                .andExpect(jsonPath("$.instance").value(path));
        verifyNoInteractions(support);
    }

    @Test
    void customersCannotReachTheOpsQueue() throws Exception {
        mvc.perform(get("/api/v1/ops/complaints").with(customer()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
        verifyNoInteractions(store);
    }

    @Test
    void staffCannotUseTheCustomerComplaintEndpoints() throws Exception {
        mvc.perform(get("/api/v1/complaints").with(staff("SUPPORT_AGENT"))).andExpect(status().isForbidden());
    }

    @Test
    void anonymousCallersGetA401Problem() throws Exception {
        mvc.perform(get("/api/v1/complaints"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Authentication is required for this resource."));
    }

    // ----- Outage operations -----

    @Test
    void declaringAnOutageValidatesItsSeverityAndText() throws Exception {
        mvc.perform(post("/api/v1/ops/outages").with(staff("FIELD_ENGINEER")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"regionZone\":\"West\",\"city\":\"Pune\",\"affectedPincodes\":[],\"title\":\"\","
                                + "\"description\":\"Fault\",\"severity\":\"MINOR\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.severity").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.title").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.affectedPincodes").value(notNullValue()));
        verifyNoInteractions(support);
    }

    @Test
    void aValidOutageAnswers201() throws Exception {
        when(support.declare(any(), any(), eq("FIELD_ENGINEER"), any())).thenReturn(outage());

        mvc.perform(post("/api/v1/ops/outages").with(staff("FIELD_ENGINEER")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"regionZone\":\"West\",\"city\":\"Pune\",\"affectedPincodes\":[\"411001\"],"
                                + "\"title\":\"Feeder trip\",\"description\":\"Fault on feeder 7.\","
                                + "\"severity\":\"UNPLANNED\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.incidentCode").value("OUT-SLICE001"));
    }

    @Test
    void anOutageUpdateNeedsAKnownStatusAndAVersion() throws Exception {
        mvc.perform(patch("/api/v1/ops/outages/" + UUID.randomUUID()).with(staff("FIELD_ENGINEER"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"DONE\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.status").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.version").value(notNullValue()));
        verifyNoInteractions(support);
    }

    @Test
    void aValidOutageUpdateIsPassedOn() throws Exception {
        UUID id = UUID.randomUUID();
        when(support.changeOutage(eq(id), any(), any(), eq("SUPER_ADMIN"), any())).thenReturn(outage());

        mvc.perform(patch("/api/v1/ops/outages/" + id).with(staff("SUPER_ADMIN")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"RESOLVED\",\"version\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESTORING"));
    }

    @Test
    void theOpsOutageListCanIncludeResolvedOnes() throws Exception {
        when(store.outages(true, null)).thenReturn(List.of(outage()));

        mvc.perform(get("/api/v1/ops/outages").param("includeResolved", "true").with(staff("SUPPORT_AGENT")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)));
        verify(store).outages(true, null);
    }

    private static SupportStore.Complaint complaint(UUID id) {
        return new SupportStore.Complaint(id, "TKT-SLICE001", ACCOUNT.id(), null, null, "BILLING", "MEDIUM", "OPEN",
                "Bill too high", "The May bill is double the April bill.", "9000000002", null, NOW.plusHours(48),
                false, null, null, null, null, NOW, NOW, 0);
    }

    private static SupportStore.Outage outage() {
        return new SupportStore.Outage(UUID.randomUUID(), "OUT-SLICE001", "West", "Pune", List.of("411001"),
                "Feeder trip", "Fault on feeder 7.", "UNPLANNED", "RESTORING", NOW, null, null, NOW, NOW, 1);
    }

    private static JwtRequestPostProcessor customer() {
        return jwt().jwt(token -> token.subject(USER.toString()).claim("role", "CUSTOMER"))
                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"));
    }

    private static JwtRequestPostProcessor staff(String role) {
        return jwt().jwt(token -> token.subject(UUID.randomUUID().toString()).claim("role", role))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }
}
