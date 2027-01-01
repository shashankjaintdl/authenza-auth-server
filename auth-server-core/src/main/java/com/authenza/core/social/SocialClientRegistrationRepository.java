package com.authenza.core.social;

import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Platform Google (and later GitHub) registrations from {@code app.social}.
 * Boots with zero registrations when {@code GOOGLE_CLIENT_ID} is unset.
 * Per-tenant BYO overlay is Phase D — see the social login design.
 */
public class SocialClientRegistrationRepository
        implements ClientRegistrationRepository, Iterable<ClientRegistration> {

    private final Map<String, ClientRegistration> registrations;

    public SocialClientRegistrationRepository(List<ClientRegistration> registrations) {
        Map<String, ClientRegistration> map = new LinkedHashMap<>();
        if (registrations != null) {
            for (ClientRegistration registration : registrations) {
                if (registration != null) {
                    map.put(registration.getRegistrationId(), registration);
                }
            }
        }
        this.registrations = Collections.unmodifiableMap(map);
    }

    @Override
    public ClientRegistration findByRegistrationId(String registrationId) {
        return registrationId == null ? null : registrations.get(registrationId);
    }

    @Override
    public Iterator<ClientRegistration> iterator() {
        return registrations.values().iterator();
    }
}
