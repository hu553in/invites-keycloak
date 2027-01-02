package com.github.hu553in.invites_keycloak.controller

import com.github.hu553in.invites_keycloak.client.KeycloakAdminClient
import com.github.hu553in.invites_keycloak.config.props.InviteProps
import com.github.hu553in.invites_keycloak.controller.InviteAdminFormSupport.RoleFetchResult
import com.github.hu553in.invites_keycloak.controller.InviteAdminFormSupport.addExpiryMetadata
import com.github.hu553in.invites_keycloak.controller.InviteAdminFormSupport.configuredRoles
import com.github.hu553in.invites_keycloak.controller.InviteAdminFormSupport.ensureFormPresent
import com.github.hu553in.invites_keycloak.controller.InviteAdminFormSupport.nameOrSystem
import com.github.hu553in.invites_keycloak.controller.InviteAdminFormSupport.populateFormMetadata
import com.github.hu553in.invites_keycloak.controller.InviteAdminFormSupport.resolveRealmOrDefault
import com.github.hu553in.invites_keycloak.controller.InviteAdminFormSupport.rolesForView
import com.github.hu553in.invites_keycloak.controller.InviteAdminFormSupport.validateExpiryMinutes
import com.github.hu553in.invites_keycloak.controller.InviteAdminFormSupport.validateRealm
import com.github.hu553in.invites_keycloak.controller.InviteAdminMappings.buildInviteLink
import com.github.hu553in.invites_keycloak.controller.InviteAdminMappings.toView
import com.github.hu553in.invites_keycloak.exception.ActiveInviteExistsException
import com.github.hu553in.invites_keycloak.service.InviteService
import com.github.hu553in.invites_keycloak.service.MailService
import com.github.hu553in.invites_keycloak.util.ERROR_COUNT_KEY
import com.github.hu553in.invites_keycloak.util.INVITE_CREATED_ID_KEY
import com.github.hu553in.invites_keycloak.util.INVITE_EMAIL_KEY
import com.github.hu553in.invites_keycloak.util.INVITE_EXPIRY_MINUTES_KEY
import com.github.hu553in.invites_keycloak.util.INVITE_ID_KEY
import com.github.hu553in.invites_keycloak.util.KEYCLOAK_OPERATION_KEY
import com.github.hu553in.invites_keycloak.util.KEYCLOAK_REALM_KEY
import com.github.hu553in.invites_keycloak.util.MAIL_STATUS_KEY
import com.github.hu553in.invites_keycloak.util.MessageCodes
import com.github.hu553in.invites_keycloak.util.UiMessageLevels
import com.github.hu553in.invites_keycloak.util.dedupedEventForAppError
import com.github.hu553in.invites_keycloak.util.eventForAppError
import com.github.hu553in.invites_keycloak.util.isClientSideAppFailure
import com.github.hu553in.invites_keycloak.util.logger
import com.github.hu553in.invites_keycloak.util.maskSensitive
import com.github.hu553in.invites_keycloak.util.msg
import com.github.hu553in.invites_keycloak.util.withInviteContextInMdc
import com.github.hu553in.invites_keycloak.util.withMdc
import jakarta.validation.Valid
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Positive
import org.slf4j.spi.LoggingEventBuilder
import org.springframework.context.MessageSource
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.validation.BindingResult
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import java.time.Clock
import java.time.Duration
import java.util.*

@Controller
@RequestMapping("/admin/invite")
@Validated
class InviteAdminController(
    private val inviteService: InviteService,
    private val mailService: MailService,
    private val inviteProps: InviteProps,
    private val keycloakAdminClient: KeycloakAdminClient,
    private val clock: Clock,
    private val messageSource: MessageSource,
) {

    private val log by logger()

    @GetMapping
    fun listInvites(model: Model): String {
        val now = clock.instant()
        model.addAttribute("invites", inviteService.listInvites().map { it.toView(now) })
        addExpiryMetadata(model, inviteProps)
        log.atDebug().log { "Rendering admin invite list" }
        return "admin/invite/list"
    }

    @GetMapping("/new")
    fun newInviteForm(@RequestParam(required = false) realm: String?, model: Model): String {
        val selectedRealm = resolveRealmOrDefault(realm, inviteProps)
        prepareForm(model, selectedRealm)
        log.atDebug()
            .addKeyValue(KEYCLOAK_REALM_KEY) { selectedRealm }
            .log { "Rendering admin invite form" }
        return "admin/invite/new"
    }

    @PostMapping
    fun createInvite(
        @ModelAttribute("inviteForm") @Valid inviteForm: InviteForm,
        bindingResult: BindingResult,
        model: Model,
        redirectAttributes: RedirectAttributes,
        authentication: Authentication?,
        locale: Locale,
    ): String {
        val validatedRealm = validateRealm(inviteForm.realm, inviteProps, bindingResult)
        val expiryDuration = validateExpiryMinutes(inviteForm.expiryMinutes, inviteProps, bindingResult)
        val rolesToUse = validatedRealm?.let { resolveRolesForSubmission(it, inviteForm.roles, bindingResult) }

        val validInputs = validatedRealm != null && expiryDuration != null && rolesToUse != null
        if (bindingResult.hasErrors() || !validInputs) {
            return handleCreateInviteValidationFailure(
                inviteForm = inviteForm,
                model = model,
                validatedRealm = validatedRealm,
                bindingResult = bindingResult,
            )
        }

        return try {
            createInviteAndRedirect(
                realm = validatedRealm,
                expiryDuration = expiryDuration,
                rolesToUse = rolesToUse,
                inviteForm = inviteForm,
                redirectAttributes = redirectAttributes,
                authentication = authentication,
                locale = locale,
            )
        } catch (e: ActiveInviteExistsException) {
            handleDuplicateInvite(
                e = e,
                inviteForm = inviteForm,
                bindingResult = bindingResult,
                model = model,
            )
        } catch (
            // Map unexpected creation failures to a form error view.
            @Suppress("TooGenericExceptionCaught")
            e: Exception,
        ) {
            handleCreateInviteError(
                e = e,
                inviteForm = inviteForm,
                bindingResult = bindingResult,
                model = model,
            )
        }
    }

    private fun handleCreateInviteValidationFailure(
        inviteForm: InviteForm,
        model: Model,
        validatedRealm: String?,
        bindingResult: BindingResult,
    ): String {
        val realmForForm = validatedRealm ?: resolveRealmOrDefault(inviteForm.realm, inviteProps)
        inviteForm.realm = realmForForm
        if (inviteForm.roles.isEmpty()) {
            inviteForm.roles.addAll(configuredRoles(realmForForm, inviteProps))
        }
        log.atDebug()
            .addKeyValue(KEYCLOAK_REALM_KEY) { realmForForm }
            .addKeyValue(INVITE_EMAIL_KEY) { maskSensitive(inviteForm.email) }
            .addKeyValue(ERROR_COUNT_KEY) { bindingResult.errorCount }
            .log { "Invite form validation failed; re-rendering form" }
        prepareForm(model, realmForForm)
        return "admin/invite/new"
    }

    private fun createInviteAndRedirect(
        realm: String,
        expiryDuration: Duration,
        rolesToUse: Set<String>,
        inviteForm: InviteForm,
        redirectAttributes: RedirectAttributes,
        authentication: Authentication?,
        locale: Locale,
    ): String {
        val createdBy = authentication.nameOrSystem()
        val created = inviteService.createInvite(
            realm = realm,
            email = inviteForm.email,
            expiresAt = clock.instant().plus(expiryDuration),
            maxUses = inviteForm.maxUses,
            roles = rolesToUse,
            createdBy = createdBy,
        )

        val link = buildInviteLink(inviteProps, realm, created.rawToken)
        val mailStatus = sendMail(created, link, locale)
        redirectAttributes.addFlashAttribute(
            "successMessage",
            messageSource.msg(MessageCodes.Success.ADMIN_INVITE_CREATED, locale, created.invite.email),
        )
        redirectAttributes.addFlashAttribute("inviteLink", link)
        applyMailFlash(
            status = mailStatus,
            email = created.invite.email,
            redirectAttributes = redirectAttributes,
            locale = locale,
        )
        withInviteContextInMdc(created.invite.id, created.invite.realm, created.invite.email) {
            log.atInfo()
                .addKeyValue(MAIL_STATUS_KEY) { mailStatus.logValue() }
                .log { "Completed admin invite creation flow" }
        }
        return "redirect:/admin/invite"
    }

    private fun handleDuplicateInvite(
        e: ActiveInviteExistsException,
        inviteForm: InviteForm,
        bindingResult: BindingResult,
        model: Model,
    ): String {
        log.atWarn()
            .addKeyValue(KEYCLOAK_REALM_KEY) { inviteForm.realm }
            .addKeyValue(INVITE_EMAIL_KEY) { maskSensitive(inviteForm.email) }
            .setCause(e)
            .log { "Active invite already exists" }
        bindingResult.rejectValue(
            "email",
            MessageCodes.ErrorCode.ADMIN_EMAIL_DUPLICATE,
            arrayOf(maskSensitive(e.email), e.realm),
            null,
        )
        val realmForRetry = resolveRealmOrDefault(inviteForm.realm, inviteProps)
        inviteForm.realm = realmForRetry
        prepareForm(model, realmForRetry)
        return "admin/invite/new"
    }

    private fun handleCreateInviteError(
        e: Exception,
        inviteForm: InviteForm,
        bindingResult: BindingResult,
        model: Model,
    ): String {
        log.dedupedEventForAppError(e)
            .addKeyValue(KEYCLOAK_REALM_KEY) { inviteForm.realm }
            .addKeyValue(INVITE_EMAIL_KEY) { maskSensitive(inviteForm.email) }
            .setCause(e)
            .log { "Failed to create invite" }
        val errorMessage = if (e.isClientSideAppFailure()) {
            MessageCodes.AdminError.CREATE_INVITE_INPUT_INVALID
        } else {
            MessageCodes.AdminError.CREATE_INVITE_SERVER_ERROR
        }
        bindingResult.reject(errorMessage)
        val realmForRetry = resolveRealmOrDefault(inviteForm.realm, inviteProps)
        inviteForm.realm = realmForRetry
        prepareForm(model, realmForRetry)
        return "admin/invite/new"
    }

    @PostMapping("/{id}/revoke")
    fun revokeInvite(
        @PathVariable id: UUID,
        redirectAttributes: RedirectAttributes,
        authentication: Authentication?,
        locale: Locale,
    ): String {
        var inviteContext: Pair<String, String>? = null
        return runCatching {
            val invite = inviteService.get(id).also {
                inviteContext = it.realm to it.email
            }
            withInviteContextInMdc(id, invite.realm, invite.email) {
                inviteService.revoke(id, authentication.nameOrSystem())
                redirectAttributes.addFlashAttribute(
                    "successMessage",
                    messageSource.msg(MessageCodes.Success.ADMIN_INVITE_REVOKED, locale, invite.email),
                )
            }
            "redirect:/admin/invite"
        }.getOrElse {
            logInviteAdminActionFailure(
                error = it,
                inviteId = id,
                inviteContext = inviteContext,
                message = "Failed to revoke invite",
            )
            redirectAttributes.addFlashAttribute(
                "errorMessage",
                messageSource.msg(MessageCodes.AdminError.REVOKE_INVITE_FAILED, locale),
            )
            "redirect:/admin/invite"
        }
    }

    @PostMapping("/{id}/delete")
    fun deleteInvite(
        @PathVariable id: UUID,
        redirectAttributes: RedirectAttributes,
        authentication: Authentication?,
        locale: Locale,
    ): String {
        var inviteContext: Pair<String, String>? = null
        return runCatching {
            val deleted = inviteService.delete(id, authentication.nameOrSystem()).also {
                inviteContext = it.realm to it.email
            }
            withInviteContextInMdc(id, deleted.realm, deleted.email) {
                redirectAttributes.addFlashAttribute(
                    "successMessage",
                    messageSource.msg(MessageCodes.Success.ADMIN_INVITE_DELETED, locale, deleted.email),
                )
            }
            "redirect:/admin/invite"
        }.getOrElse {
            logInviteAdminActionFailure(
                error = it,
                inviteId = id,
                inviteContext = inviteContext,
                message = "Failed to delete invite",
            )
            redirectAttributes.addFlashAttribute(
                "errorMessage",
                messageSource.msg(MessageCodes.AdminError.DELETE_INVITE_FAILED, locale),
            )
            "redirect:/admin/invite"
        }
    }

    @PostMapping("/{id}/resend")
    fun resendInvite(
        @PathVariable id: UUID,
        @RequestParam("expiryMinutes") expiryMinutes: Long?,
        redirectAttributes: RedirectAttributes,
        authentication: Authentication?,
        locale: Locale,
    ): String {
        val expiryDuration = validateExpiryMinutes(expiryMinutes, inviteProps)
        if (expiryDuration == null) {
            log.atWarn()
                .addKeyValue(INVITE_ID_KEY) { id }
                .addKeyValue(INVITE_EXPIRY_MINUTES_KEY) { expiryMinutes }
                .log { "Refusing to resend invite due to invalid expiryMinutes" }
            redirectAttributes.addFlashAttribute(
                "errorMessage",
                messageSource.msg(
                    MessageCodes.AdminError.EXPIRY_RANGE_INVALID,
                    locale,
                    inviteProps.expiry.min.toMinutes(),
                    inviteProps.expiry.max.toMinutes(),
                ),
            )
            return "redirect:/admin/invite"
        }

        return resendInviteInternal(
            id = id,
            expiryDuration = expiryDuration,
            redirectAttributes = redirectAttributes,
            authentication = authentication,
            locale = locale,
        )
    }

    private fun resendInviteInternal(
        id: UUID,
        expiryDuration: Duration,
        redirectAttributes: RedirectAttributes,
        authentication: Authentication?,
        locale: Locale,
    ): String {
        var inviteContext: Pair<String, String>? = null
        return runCatching {
            val invite = inviteService.get(id).also {
                inviteContext = it.realm to it.email
            }

            withInviteContextInMdc(invite.id, invite.realm, invite.email) {
                val allowedRoles = fetchAllowedRolesForResend(
                    realm = invite.realm,
                    roles = invite.roles,
                    redirectAttributes = redirectAttributes,
                    locale = locale,
                )
                when {
                    allowedRoles == null -> "redirect:/admin/invite"

                    invite.roles.isNotEmpty() && !allowedRoles.containsAll(invite.roles) ->
                        refuseResendDueToMissingRoles(redirectAttributes, locale)

                    else -> {
                        val created = inviteService.resendInvite(
                            inviteId = id,
                            expiresAt = clock.instant().plus(expiryDuration),
                            createdBy = authentication.nameOrSystem(),
                        )
                        val realm = created.invite.realm
                        val link = buildInviteLink(inviteProps, realm, created.rawToken)
                        val mailStatus = sendMail(created, link, locale)

                        redirectAttributes.addFlashAttribute(
                            "successMessage",
                            messageSource.msg(MessageCodes.Success.ADMIN_INVITE_RESENT, locale, created.invite.email),
                        )
                        redirectAttributes.addFlashAttribute("inviteLink", link)
                        applyMailFlash(
                            status = mailStatus,
                            email = created.invite.email,
                            redirectAttributes = redirectAttributes,
                            locale = locale,
                        )
                        log.atInfo()
                            .addKeyValue(INVITE_CREATED_ID_KEY) { created.invite.id }
                            .addKeyValue(MAIL_STATUS_KEY) { mailStatus.logValue() }
                            .log { "Completed admin invite resend flow" }
                        "redirect:/admin/invite"
                    }
                }
            }
        }.getOrElse {
            logInviteAdminActionFailure(
                error = it,
                inviteId = id,
                inviteContext = inviteContext,
                message = "Failed to resend invite",
            )
            redirectAttributes.addFlashAttribute(
                "errorMessage",
                messageSource.msg(MessageCodes.AdminError.RESEND_INVITE_FAILED, locale),
            )
            "redirect:/admin/invite"
        }
    }

    private fun fetchAllowedRolesForResend(
        realm: String,
        roles: Set<String>,
        redirectAttributes: RedirectAttributes,
        locale: Locale,
    ): Set<String>? {
        if (roles.isEmpty()) {
            return emptySet()
        }
        return runCatching { keycloakAdminClient.listRealmRoles(realm).toSet() }
            .onFailure {
                logRoleFetchFailure(
                    error = it,
                    operation = "list_realm_roles_for_resend",
                    message = "Failed to fetch realm roles before resend (Keycloak client logged details)",
                )
                redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    messageSource.msg(MessageCodes.AdminError.RESEND_ROLES_UNAVAILABLE, locale),
                )
            }
            .getOrNull()
    }

    private fun refuseResendDueToMissingRoles(redirectAttributes: RedirectAttributes, locale: Locale): String {
        log.atWarn()
            .log { "Refusing to resend invite because some roles are missing in Keycloak" }
        redirectAttributes.addFlashAttribute(
            "errorMessage",
            messageSource.msg(MessageCodes.AdminError.RESEND_ROLES_MISSING, locale),
        )
        return "redirect:/admin/invite"
    }

    private fun sendMail(
        created: InviteService.CreatedInvite,
        link: String,
        locale: Locale,
    ): MailService.MailSendStatus = mailService.sendInviteEmail(
        MailService.InviteMailData(
            inviteId = created.invite.id,
            realm = created.invite.realm,
            email = created.invite.email,
            link = link,
            expiresAt = created.invite.expiresAt,
        ),
        locale,
    )

    private fun applyMailFlash(
        status: MailService.MailSendStatus,
        email: String,
        redirectAttributes: RedirectAttributes,
        locale: Locale,
    ) {
        val (message, severity) = when (status) {
            MailService.MailSendStatus.OK ->
                messageSource.msg(
                    MessageCodes.Success.ADMIN_INVITE_EMAIL_SENT,
                    locale,
                    email,
                ) to UiMessageLevels.INFO

            MailService.MailSendStatus.NOT_CONFIGURED ->
                messageSource.msg(
                    MessageCodes.AdminError.MAIL_NOT_SENT_SMTP_NOT_CONFIGURED,
                    locale,
                ) to UiMessageLevels.WARNING

            MailService.MailSendStatus.FAIL ->
                messageSource.msg(MessageCodes.AdminError.MAIL_NOT_SENT_CHECK_LOGS, locale) to UiMessageLevels.ERROR
        }
        redirectAttributes.addFlashAttribute("mailStatusMessage", message)
        redirectAttributes.addFlashAttribute("mailStatusLevel", severity)
    }

    private fun prepareForm(model: Model, realm: String) {
        val configuredRoles = configuredRoles(realm, inviteProps)
        val rolesVisible = configuredRoles.isNotEmpty()
        val roleFetch = if (rolesVisible) {
            fetchRoles(realm)
        } else {
            RoleFetchResult(emptyList(), null, available = true)
        }
        val roleOptions = if (rolesVisible) {
            rolesForView(realm, inviteProps, roleFetch)
        } else {
            emptyList()
        }
        val rolesAvailable = if (rolesVisible) {
            roleFetch.available
        } else {
            true
        }
        ensureFormPresent(
            model = model,
            realm = realm,
            inviteProps = inviteProps,
            rolesAvailable = rolesAvailable,
            allowedRoles = roleOptions.toSet(),
        )
        if (rolesVisible && !roleFetch.available) {
            val form = model.getAttribute("inviteForm") as? InviteForm
            form?.roles?.clear()
        }
        populateFormMetadata(
            model = model,
            realm = realm,
            inviteProps = inviteProps,
            roleFetch = roleFetch,
            roleOptions = roleOptions,
            rolesVisible = rolesVisible,
            rolesAvailable = rolesAvailable,
        )
    }

    private fun fetchRoles(realm: String): RoleFetchResult = withMdc(KEYCLOAK_REALM_KEY to realm) {
        runCatching {
            val roles = keycloakAdminClient.listRealmRoles(realm)
            RoleFetchResult(roles, null, available = true)
        }.getOrElse {
            logRoleFetchFailure(
                error = it,
                operation = "list_realm_roles_for_form",
                message = "Failed to fetch roles for realm (Keycloak client logged details)",
            )
            RoleFetchResult(
                roles = emptyList(),
                errorMessage = MessageCodes.AdminError.ROLES_UNAVAILABLE_FOR_FORM,
                available = false,
            )
        }
    }

    private fun resolveRolesForSubmission(
        realm: String,
        requestedRoles: Set<String>,
        bindingResult: BindingResult,
    ): Set<String>? = withMdc(KEYCLOAK_REALM_KEY to realm) {
        val sanitizedRoles = requestedRoles
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toCollection(LinkedHashSet())

        val rolesToUse = if (sanitizedRoles.isEmpty()) {
            configuredRoles(realm, inviteProps)
        } else {
            sanitizedRoles
        }
        if (rolesToUse.isEmpty()) {
            rolesToUse.takeUnless { bindingResult.hasErrors() }
        } else {
            val allowedRoles = runCatching { keycloakAdminClient.listRealmRoles(realm).toSet() }
                .onFailure {
                    logRoleFetchFailure(
                        error = it,
                        operation = "list_realm_roles_for_validation",
                        message = "Failed to fetch roles for validation (Keycloak client logged details)",
                    )
                    bindingResult.reject(
                        MessageCodes.ErrorCode.ADMIN_ROLES_UNAVAILABLE,
                        emptyArray(),
                        null,
                    )
                }
                .getOrNull()

            if (allowedRoles != null && !allowedRoles.containsAll(rolesToUse)) {
                bindingResult.rejectValue(
                    "roles",
                    MessageCodes.ErrorCode.ADMIN_ROLES_INVALID,
                )
            }

            rolesToUse.takeUnless { bindingResult.hasErrors() }
        }
    }

    private fun logInviteAdminActionFailure(
        error: Throwable,
        inviteId: UUID,
        inviteContext: Pair<String, String>?,
        message: String,
    ) {
        log.dedupedEventForAppError(error)
            .addKeyValue(INVITE_ID_KEY) { inviteId }
            .addOptionalInviteContext(inviteContext)
            .setCause(error)
            .log { message }
    }

    private fun logRoleFetchFailure(error: Throwable, operation: String, message: String) {
        log.eventForAppError(error)
            .addKeyValue(KEYCLOAK_OPERATION_KEY) { operation }
            .setCause(error)
            .log { message }
    }

    data class InviteForm(
        @field:NotBlank(message = "{validation.inviteForm.realm.required}")
        var realm: String = "",
        @field:NotBlank(message = "{validation.inviteForm.email.required}")
        @field:Email(message = "{validation.inviteForm.email.invalid}")
        var email: String = "",
        @field:Positive(message = "{validation.inviteForm.expiryMinutes.positive}")
        var expiryMinutes: Long = 0,
        @field:Min(value = 1, message = "{validation.inviteForm.maxUses.min}")
        var maxUses: Int = 1,
        var roles: MutableSet<String> = linkedSetOf(),
    )
}

private fun LoggingEventBuilder.addOptionalInviteContext(inviteContext: Pair<String, String>?): LoggingEventBuilder {
    inviteContext ?: return this
    return this
        .addKeyValue(KEYCLOAK_REALM_KEY) { inviteContext.first }
        .addKeyValue(INVITE_EMAIL_KEY) { maskSensitive(inviteContext.second) }
}
