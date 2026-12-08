package com.powerbill.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
import java.util.Set;
import java.util.UUID;

import com.powerbill.common.RequestContext;
import com.powerbill.common.WebSliceSupport;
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

/** Filters, request validation, role checks and problem bodies for the staff and user administration endpoints. */
@WebMvcTest(StaffController.class)
@Import(WebSliceSupport.class)
class StaffControllerSliceTests {
    private static final UUID ADMIN = UUID.randomUUID();

    @Autowired MockMvc mvc;
    @MockitoBean StaffService staff;

    @Test
    void assignableStaffDefaultsToAgentsEngineersAndAdmins() throws Exception {
        when(staff.activeStaff(Set.of("SUPPORT_AGENT", "FIELD_ENGINEER", "SUPER_ADMIN"))).thenReturn(List.of());

        mvc.perform(get("/api/v1/ops/staff").with(user("BILLING_OFFICER"))).andExpect(status().isOk());
        verify(staff).activeStaff(Set.of("SUPPORT_AGENT", "FIELD_ENGINEER", "SUPER_ADMIN"));
    }

    @Test
    void assignableStaffFiltersByOneKnownRole() throws Exception {
        when(staff.activeStaff(Set.of("FIELD_ENGINEER"))).thenReturn(List.of());

        mvc.perform(get("/api/v1/ops/staff").param("role", "FIELD_ENGINEER").with(user("SUPPORT_AGENT")))
                .andExpect(status().isOk());
        verify(staff).activeStaff(Set.of("FIELD_ENGINEER"));
    }

    @Test
    void assignableStaffRejectsAnUnknownRoleWithAProblem() throws Exception {
        mvc.perform(get("/api/v1/ops/staff").param("role", "CUSTOMER").with(user("SUPPORT_AGENT"))
                        .header("X-Request-Id", "staff-slice"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("Unknown staff role."))
                .andExpect(jsonPath("$.correlationId").value("staff-slice"));
        verifyNoInteractions(staff);
    }

    @Test
    void userSearchNormalisesTheQueryAndAcceptsTheCustomerRole() throws Exception {
        when(staff.users("ananya", "CUSTOMER", 1, 50)).thenReturn(new StaffService.Page(List.of(), 1, 50, 0));

        mvc.perform(get("/api/v1/ops/users").param("q", "  Ananya ").param("role", "CUSTOMER").param("page", "1")
                        .param("size", "50").with(user("SUPER_ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(50));
    }

    @Test
    void userSearchDefaultsToTheFirstPageOfAllRoles() throws Exception {
        when(staff.users("", null, 0, 20)).thenReturn(new StaffService.Page(List.of(), 0, 20, 0));

        mvc.perform(get("/api/v1/ops/users").with(user("SUPER_ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));
    }

    @Test
    void userSearchRejectsInvalidPagingFiltersAndOverlongQueries() throws Exception {
        String[][] invalid = {{"page", "-1"}, {"size", "0"}, {"size", "101"}, {"q", "x".repeat(255)},
                {"role", "OWNER"}};
        for (String[] param : invalid) {
            mvc.perform(get("/api/v1/ops/users").param(param[0], param[1]).with(user("SUPER_ADMIN")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail").value("Invalid filters or paging."));
        }
        verifyNoInteractions(staff);
    }

    @Test
    void onlySuperAdminsCanListUsers() throws Exception {
        mvc.perform(get("/api/v1/ops/users").with(user("BILLING_OFFICER")))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Access to this resource is denied."));
    }

    @Test
    void anonymousCallersCannotListStaff() throws Exception {
        mvc.perform(get("/api/v1/ops/staff"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void creatingStaffReportsEveryInvalidField() throws Exception {
        mvc.perform(post("/api/v1/ops/users").with(user("SUPER_ADMIN")).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"not-an-email","fullName":"","mobileNumber":"12345",
                                 "role":"CUSTOMER","temporaryPassword":"short"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("One or more fields are invalid."))
                .andExpect(jsonPath("$.fieldErrors.email").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.fullName").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.mobileNumber").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.role").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.temporaryPassword").value(notNullValue()));
        verifyNoInteractions(staff);
    }

    @Test
    void creatingStaffAnswers201AndAuditsATruncatedUserAgent() throws Exception {
        var created = new StaffService.UserRow(UUID.randomUUID(), "agent@example.test", "Asha Agent", "9876543210",
                "SUPPORT_AGENT", "ACTIVE", true, 0, OffsetDateTime.now());
        when(staff.create(any(), eq(ADMIN), any())).thenReturn(created);

        mvc.perform(post("/api/v1/ops/users").with(user("SUPER_ADMIN")).contentType(MediaType.APPLICATION_JSON)
                        .header("User-Agent", "a".repeat(300)).header("X-Request-Id", "create-staff")
                        .content("""
                                {"email":"agent@example.test","fullName":"Asha Agent","mobileNumber":"9876543210",
                                 "role":"SUPPORT_AGENT","temporaryPassword":"a-long-temporary-secret"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("SUPPORT_AGENT"));

        ArgumentCaptor<RequestContext> request = ArgumentCaptor.forClass(RequestContext.class);
        verify(staff).create(any(), eq(ADMIN), request.capture());
        assertThat(request.getValue().userAgent()).hasSize(255);
        assertThat(request.getValue().correlationId()).isEqualTo("create-staff");
    }

    @Test
    void changingAccessRequiresAValidRoleStatusAndSessionVersion() throws Exception {
        mvc.perform(patch("/api/v1/ops/users/" + UUID.randomUUID()).with(user("SUPER_ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"OWNER\",\"status\":\"LOCKED\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.role").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.status").value(notNullValue()))
                .andExpect(jsonPath("$.fieldErrors.sessionVersion").value(notNullValue()));
        verifyNoInteractions(staff);
    }

    @Test
    void changingAccessPassesTheAdminAsTheActor() throws Exception {
        UUID target = UUID.randomUUID();
        var changed = new StaffService.UserRow(target, "agent@example.test", "Asha Agent", "9876543210",
                "FIELD_ENGINEER", "ACTIVE", true, 3, OffsetDateTime.now());
        when(staff.change(eq(target), any(), eq(ADMIN), any())).thenReturn(changed);

        mvc.perform(patch("/api/v1/ops/users/" + target).with(user("SUPER_ADMIN"))
                        .header("User-Agent", "JUnit").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"FIELD_ENGINEER\",\"sessionVersion\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionVersion").value(3));

        ArgumentCaptor<RequestContext> request = ArgumentCaptor.forClass(RequestContext.class);
        verify(staff).change(eq(target), any(), eq(ADMIN), request.capture());
        assertThat(request.getValue().userAgent()).isEqualTo("JUnit");
    }

    private static JwtRequestPostProcessor user(String role) {
        UUID subject = role.equals("SUPER_ADMIN") ? ADMIN : UUID.randomUUID();
        return jwt().jwt(token -> token.subject(subject.toString()).claim("role", role))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }
}
