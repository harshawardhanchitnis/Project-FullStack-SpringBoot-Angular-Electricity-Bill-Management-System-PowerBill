package com.powerbill.identity;

import java.util.Optional;
import java.util.UUID;

import com.powerbill.common.RequestContext;

public interface CustomerIdentity {
    /**
     * Self-registration. Returns the new user, or empty when the email already has an account; in that case the owner
     * is emailed instead, so the response cannot be used to learn which addresses are registered.
     */
    Optional<UUID> registerCustomer(String email, String password, String fullName, String mobileNumber,
            RequestContext request);

    UUID provisionCustomer(String email, String password, String fullName, String mobileNumber, RequestContext request);

    UUID seedDemoCustomer(String email, String password, String fullName, String mobileNumber);
}
