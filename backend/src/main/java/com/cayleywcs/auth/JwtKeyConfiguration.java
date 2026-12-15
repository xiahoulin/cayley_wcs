package com.cayleywcs.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class JwtKeyConfiguration {
    @Bean
    BusinessJwtKeys businessJwtKeys(@Value("${cayleywcs.auth.jwt-mode:HS256}") String mode,
                                    @Value("${cayleywcs.auth.jwt-key-dir:}") String directory,
                                    @Value("${cayleywcs.auth.jwt-kid:}") String kid,
                                    @Value("${cayleywcs.auth.jwt-hs-accept-until:0}") long hsUntil) {
        return BusinessJwtKeys.load("wcs", mode, directory, kid, hsUntil);
    }
}
