package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.transfer.ComponentTemplateService
import io.mszymanski.orknux.server.transfer.ComponentImporter
import io.mszymanski.orknux.server.transfer.EnvelopeInvalidException
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.stereotype.Controller
import io.mszymanski.orknux.server.attachment.InstallationSettings
import org.springframework.security.core.context.SecurityContextHolder

class MarketTemplateInput(
    val slug: String,
    val version: String,
    val summary: String,
    val tags: List<String>,
    val notes: String,
    val envelope: String,
)

data class MarketTemplateVersion(val version: String, val published: String, val notes: String)

data class MarketTemplate(
    val slug: String,
    val author: String,
    val name: String,
    val summary: String,
    val description: String,
    val formatVersion: Int,
    val tags: List<String>,
    val version: String,
    val published: String,
    val url: String,
    val versions: List<MarketTemplateVersion>,
    val envelope: String?,
)

/** Installation administrators preview a release before publishing it through createComponentTemplate. */
@Controller
class TemplateMarketAPI(
    private val access: WorkspaceAccess,
    private val marketplace: Marketplace,
    private val templates: ComponentTemplateService,
    private val importer: ComponentImporter,
    private val audit: WorkspaceAuditRecorder,
    private val settings: InstallationSettings,
) {
    @QueryMapping
    fun marketTemplates(@Argument query: String?, @Argument tag: String?): List<MarketTemplate> {
        access.requireAdmin()
        return marketplace.marketTemplates(query, tag)
    }

    @QueryMapping
    fun marketTemplate(@Argument slug: String, @Argument version: String?): MarketTemplate? {
        access.requireAdmin()
        val release = marketplace.marketTemplate(slug, version) ?: return null
        val details = importer.describe(requireNotNull(release.envelope))
        if (details.formatVersion != release.formatVersion) {
            throw EnvelopeInvalidException("The template format differs from the catalog entry.")
        }
        return release
    }

    @QueryMapping
    fun templatePublishingEnabled(): Boolean {
        access.requireAdmin()
        return settings.templatePublishing()
    }

    @MutationMapping
    fun setTemplatePublishingEnabled(@Argument enabled: Boolean): Boolean {
        access.requireAdmin()
        settings.setTemplatePublishing(enabled, SecurityContextHolder.getContext().authentication!!.name)
        val state = if (enabled) "enabled" else "disabled"
        audit.record(null, WorkspaceAuditCategory.WORKSPACE, "Public template publishing $state")
        return enabled
    }

    @MutationMapping
    fun submitMarketTemplate(@Argument id: Long, @Argument input: MarketTemplateInput): TemplateSubmission {
        access.requireAdmin()
        if (!settings.templatePublishing()) throw EnvelopeInvalidException("Public template publishing is disabled.")
        val template = templates.forMarketplace(id, input.envelope)
        val submission = marketplace.submitTemplate(template, input)
        audit.record(null, WorkspaceAuditCategory.WORKSPACE, "Template ${template.name} submitted for marketplace confirmation")
        return submission
    }

    @QueryMapping
    fun templateSubmissionStatus(@Argument id: String): TemplateSubmissionStatus {
        access.requireAdmin()
        return marketplace.submissionStatus(id)
    }
}

data class TemplateSubmission(val id: String, val confirmUrl: String, val expires: String)
data class TemplateSubmissionStatus(
    val status: String,
    val error: String?,
    val slug: String? = null,
    val url: String? = null,
)
