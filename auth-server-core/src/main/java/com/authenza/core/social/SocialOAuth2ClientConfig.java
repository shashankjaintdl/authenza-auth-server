package com.authenza.core.social;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;

@Configuration
public class SocialOAuth2ClientConfig {

    @Bean
    public ClientRegistrationRepository clientRegistrationRepository(
            SocialProviderRegistry registry,
            SocialAuthProperties properties) {
        return new SocialClientRegistrationRepository(registry.registrations(properties));
    }

    @Bean
    public SocialLoginGuardFilter socialLoginGuardFilter(
            SocialAuthPolicy socialAuthPolicy,
            SocialStateCodec stateCodec,
            SocialProviderRegistry registry,
            SocialAuthProperties properties) {
        return new SocialLoginGuardFilter(socialAuthPolicy, stateCodec, registry, properties);
    }
}
