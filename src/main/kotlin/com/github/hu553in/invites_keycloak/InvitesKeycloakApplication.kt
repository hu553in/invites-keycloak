package com.github.hu553in.invites_keycloak

import com.github.hu553in.invites_keycloak.config.BASE_PACKAGE
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication(scanBasePackages = [BASE_PACKAGE])
class InvitesKeycloakApplication

fun main(args: Array<String>) {
    // Spring Boot runApplication requires a vararg spread for CLI args.
    @Suppress("SpreadOperator")
    runApplication<InvitesKeycloakApplication>(*args)
}
