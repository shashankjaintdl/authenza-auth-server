package com.authenza.core.social;

import com.authenza.common.enums.SocialProviderId;
import com.authenza.core.social.plugin.SocialProviderPlugin;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class SocialProviderRegistry {

    private final Map<SocialProviderId, SocialProviderPlugin<?, ?>> byId =
            new EnumMap<>(SocialProviderId.class);
    private final Map<String, SocialProviderPlugin<?, ?>> byRegistrationId = new HashMap<>();

    public SocialProviderRegistry(List<SocialProviderPlugin<?, ?>> plugins) {
        for (SocialProviderPlugin<?, ?> plugin : plugins) {
            SocialProviderId id = plugin.id();
            if (byId.containsKey(id)) {
                throw new IllegalStateException("Duplicate social plugin id: " + id);
            }
            byId.put(id, plugin);
            byRegistrationId.put(id.registrationId(), plugin);
        }
    }

    public Optional<SocialProviderPlugin<?, ?>> get(SocialProviderId id) {
        return Optional.ofNullable(byId.get(id));
    }

    public Optional<SocialProviderPlugin<?, ?>> getByRegistrationId(String registrationId) {
        return Optional.ofNullable(byRegistrationId.get(registrationId));
    }

    public List<SocialProviderPlugin<?, ?>> plugins() {
        return List.copyOf(byId.values());
    }

    public List<ClientRegistration> registrations(SocialAuthProperties properties) {
        List<ClientRegistration> list = new ArrayList<>();
        for (SocialProviderPlugin<?, ?> plugin : byId.values()) {
            ClientRegistration registration = plugin.clientRegistration(properties);
            if (registration != null) {
                list.add(registration);
            }
        }
        return list;
    }

    public List<SocialLoginButton> enabledButtons(String tenantId,
                                                  SocialAuthPolicy policy,
                                                  SocialAuthProperties properties) {
        if (tenantId == null || !policy.masterEnabled(tenantId)) {
            return List.of();
        }
        List<SocialLoginButton> buttons = new ArrayList<>();
        for (SocialProviderPlugin<?, ?> plugin : byId.values()) {
            if (policy.providerEnabled(tenantId, plugin.id())
                    && plugin.clientRegistration(properties) != null) {
                buttons.add(new SocialLoginButton(
                        plugin.id().registrationId(), plugin.id().displayName()));
            }
        }
        return buttons;
    }
}
