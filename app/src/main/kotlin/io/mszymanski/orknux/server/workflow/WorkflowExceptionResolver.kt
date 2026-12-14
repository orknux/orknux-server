package io.mszymanski.orknux.server.workflow

import graphql.GraphQLError
import graphql.schema.DataFetchingEnvironment
import io.mszymanski.orknux.server.graphql.refused
import io.mszymanski.orknux.server.action.ActionFailedException
import io.mszymanski.orknux.server.action.FunctionImportedStaysTypeScriptException
import io.mszymanski.orknux.server.action.FunctionLanguageNeedsCodeException
import io.mszymanski.orknux.server.action.FunctionPythonImportsException
import io.mszymanski.orknux.server.action.ImportPythonException
import io.mszymanski.orknux.server.action.ActionInUseException
import io.mszymanski.orknux.server.action.ActionNameInvalidException
import io.mszymanski.orknux.server.action.ActionNameTakenException
import io.mszymanski.orknux.server.action.ActionNotFoundException
import io.mszymanski.orknux.server.action.ActionHeaderAmbiguousException
import io.mszymanski.orknux.server.action.ActionHeaderEmptyException
import io.mszymanski.orknux.server.action.ActionHeaderVariableElsewhereException
import io.mszymanski.orknux.server.action.ActionHoldsPlaceholderException
import io.mszymanski.orknux.server.action.ActionSettingMissingException
import io.mszymanski.orknux.server.action.ActionSubtypeMismatchException
import io.mszymanski.orknux.server.action.FunctionBuiltInException
import io.mszymanski.orknux.server.action.FunctionExternallyManagedException
import io.mszymanski.orknux.server.action.FunctionSignatureMismatchException
import io.mszymanski.orknux.server.action.FunctionImportedException
import io.mszymanski.orknux.server.action.FunctionInUseException
import io.mszymanski.orknux.server.action.ImportCycleException
import io.mszymanski.orknux.server.action.ImportNameInvalidException
import io.mszymanski.orknux.server.action.ImportNameTakenException
import io.mszymanski.orknux.server.action.ImportNotEditableException
import io.mszymanski.orknux.server.action.ImportNotFoundException
import io.mszymanski.orknux.server.action.FunctionNameInvalidException
import io.mszymanski.orknux.server.action.FunctionNameTakenException
import io.mszymanski.orknux.server.action.FunctionNotFoundException
import io.mszymanski.orknux.server.action.FunctionParamInvalidException
import io.mszymanski.orknux.server.action.FunctionCodeIncompleteException
import io.mszymanski.orknux.server.action.FunctionAnswerFailedException
import io.mszymanski.orknux.server.action.FunctionDescriptionTooLongException
import io.mszymanski.orknux.server.action.FunctionPluginNameHeldException
import io.mszymanski.orknux.server.action.FunctionPluginNeedsNoWorkspaceException
import io.mszymanski.orknux.server.action.FunctionObjectRequiredException
import io.mszymanski.orknux.server.revision.ComponentRevisionNotFoundException
import io.mszymanski.orknux.server.revision.RevisionComponentGoneException
import io.mszymanski.orknux.server.revision.RevisionNotRestorableException
import io.mszymanski.orknux.server.security.RoleBuiltInException
import io.mszymanski.orknux.server.security.RoleInUseException
import io.mszymanski.orknux.workflow.execution.WorkflowNotPublishedException
import io.mszymanski.orknux.server.security.RoleNameInvalidException
import io.mszymanski.orknux.server.security.RoleNameTakenException
import io.mszymanski.orknux.server.security.RoleNotFoundException
import io.mszymanski.orknux.server.issue.IssueAssigneeInvalidException
import io.mszymanski.orknux.server.issue.IssueAssigneeKindMissingException
import io.mszymanski.orknux.server.issue.IssueCommentEmptyException
import io.mszymanski.orknux.server.issue.IssueCommentNotFoundException
import io.mszymanski.orknux.server.issue.IssueAttachmentNotFoundException
import io.mszymanski.orknux.server.issue.IssueAttachmentNotYoursException
import io.mszymanski.orknux.server.issue.IssueCommentNotYoursException
import io.mszymanski.orknux.server.issue.IssueNotFoundException
import io.mszymanski.orknux.server.issue.IssueTitleInvalidException
import io.mszymanski.orknux.server.user.UnknownTimeZoneException
import io.mszymanski.orknux.server.user.PasswordNotSettableException
import io.mszymanski.orknux.server.user.EmailInvalidException
import io.mszymanski.orknux.server.user.PasswordTooShortException
import io.mszymanski.orknux.server.user.PasswordWrongException
import io.mszymanski.orknux.server.user.TokenNotFoundException
import io.mszymanski.orknux.server.user.TokenNotIssuableException
import io.mszymanski.orknux.server.user.UserExternallyManagedException
import io.mszymanski.orknux.server.user.UserNameInvalidException
import io.mszymanski.orknux.server.user.UserNameTakenException
import io.mszymanski.orknux.server.user.UserNotFoundException
import io.mszymanski.orknux.server.action.FunctionArgumentInvalidException
import io.mszymanski.orknux.server.action.FunctionSourceInvalidException
import io.mszymanski.orknux.server.condition.ConditionCheckMismatchException
import io.mszymanski.orknux.server.condition.ConditionCycleException
import io.mszymanski.orknux.server.condition.ConditionFunctionElsewhereException
import io.mszymanski.orknux.server.condition.ConditionFunctionNotBooleanException
import io.mszymanski.orknux.server.condition.ConditionFunctionRequiredException
import io.mszymanski.orknux.server.condition.ConditionInUseException
import io.mszymanski.orknux.server.condition.ConditionMembersRequiredException
import io.mszymanski.orknux.server.condition.ConditionNameInvalidException
import io.mszymanski.orknux.server.condition.ConditionNameTakenException
import io.mszymanski.orknux.server.condition.ConditionNotFoundException
import io.mszymanski.orknux.server.condition.ConditionPropertyMismatchException
import io.mszymanski.orknux.server.condition.ConditionValueCheckException
import io.mszymanski.orknux.server.condition.ConditionValuesRequiredException
import io.mszymanski.orknux.server.trigger.TriggerConnectionRequiredException
import io.mszymanski.orknux.server.trigger.TriggerReplyWatchRequiredException
import io.mszymanski.orknux.server.trigger.TriggerReplyWatchUnusableException
import io.mszymanski.orknux.server.trigger.TriggerActionUnsupportedException
import io.mszymanski.orknux.server.trigger.TriggerInUseException
import io.mszymanski.orknux.server.trigger.TriggerNameInvalidException
import io.mszymanski.orknux.server.trigger.TriggerNameTakenException
import io.mszymanski.orknux.server.trigger.TriggerNotFoundException
import io.mszymanski.orknux.server.trigger.TriggerPayloadInvalidException
import io.mszymanski.orknux.server.attachment.AttachmentNotFoundException
import io.mszymanski.orknux.server.attachment.AttachmentTooLargeException
import io.mszymanski.orknux.server.attachment.AttachmentsDisabledException
import io.mszymanski.orknux.server.attachment.RetentionOutOfRangeException
import io.mszymanski.orknux.server.attachment.TaskSweepIntervalOutOfRangeException
import io.mszymanski.orknux.server.attachment.TaskSweepNotConfigurableException
import io.mszymanski.orknux.server.trigger.TriggerScheduleInvalidException
import io.mszymanski.orknux.server.trigger.TriggerScheduleUnreachableException
import io.mszymanski.orknux.server.variable.VariableCatalogNameInvalidException
import io.mszymanski.orknux.server.variable.VariableCatalogNameTakenException
import io.mszymanski.orknux.server.variable.VariableCatalogNotEmptyException
import io.mszymanski.orknux.server.variable.VariableCatalogNotFoundException
import io.mszymanski.orknux.server.variable.VariableHeldAsCredentialException
import io.mszymanski.orknux.server.variable.VariableInUseException
import io.mszymanski.orknux.server.variable.VariableSecrecyHeldException
import io.mszymanski.orknux.server.variable.VariableNameInvalidException
import io.mszymanski.orknux.server.variable.VariableTypeUnknownException
import io.mszymanski.orknux.server.variable.VariableValueInvalidException
import io.mszymanski.orknux.server.variable.VariableNameTakenException
import io.mszymanski.orknux.server.variable.VariableSyncedException
import io.mszymanski.orknux.server.variable.VariableSealedException
import io.mszymanski.orknux.server.variable.FileSecretRuleInvalidException
import io.mszymanski.orknux.server.variable.VariableVaultInvalidException
import io.mszymanski.orknux.server.variable.VariableNotFoundException
import io.mszymanski.orknux.server.trigger.TriggerWebhookPathInvalidException
import io.mszymanski.orknux.server.trigger.TriggerWebhookPathRequiredException
import io.mszymanski.orknux.server.trigger.TriggerWebhookPathTakenException
import io.mszymanski.orknux.server.trigger.TriggerWebhookAuthFunctionNotBooleanException
import io.mszymanski.orknux.server.trigger.TriggerWebhookAuthFunctionRequiredException
import io.mszymanski.orknux.server.trigger.TriggerWebhookShapeRequiredException
import io.mszymanski.orknux.server.trigger.TriggerScheduleRequiredException
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter
import org.springframework.graphql.execution.ErrorType
import org.springframework.stereotype.Component

/** Same reasoning as the workspace resolver: rejections need a message a UI can show. */
@Component
class WorkflowExceptionResolver : DataFetcherExceptionResolverAdapter() {

    override fun resolveToSingleError(exception: Throwable, environment: DataFetchingEnvironment): GraphQLError? {
        val errorType = when (exception) {
            // Raised by the execution module while a run is being planned.
            is io.mszymanski.orknux.workflow.execution.WorkflowGraphEmptyException,
            is io.mszymanski.orknux.workflow.execution.WorkflowGraphCyclicException,
            // Why a run cannot honestly be started at the step somebody chose.
            // Each carries the reason as a sentence, because the panel offering
            // the button is where the answer has to be readable.
            is io.mszymanski.orknux.workflow.execution.StepNotInWorkflowException,
            is io.mszymanski.orknux.workflow.execution.StepNotInExecutionException,
            is io.mszymanski.orknux.workflow.execution.StepNeverRanException,
            is io.mszymanski.orknux.workflow.execution.BranchNotTakenException,
            is io.mszymanski.orknux.workflow.execution.BranchNotRecordedException,
            is io.mszymanski.orknux.workflow.execution.StepInputMissingException,
            is io.mszymanski.orknux.workflow.execution.ExecutionStillRunningException,
            -> ErrorType.BAD_REQUEST

            is io.mszymanski.orknux.workflow.execution.WorkflowNotFoundException,
            is io.mszymanski.orknux.workflow.execution.ExecutionNotFoundException,
            is ExecutionNotFoundException,
            -> ErrorType.NOT_FOUND

            is WorkflowNameTakenException,
            is WorkflowNameInvalidException,
            is WorkflowGraphEmptyException,
            is WorkflowNotAssignedException,
            is TriggerInUseException,
            is TriggerNameTakenException,
            is TriggerNameInvalidException,
            is TriggerActionUnsupportedException,
            is TriggerConnectionRequiredException,
            is TriggerReplyWatchRequiredException,
            is TriggerReplyWatchUnusableException,
            is TriggerScheduleRequiredException,
            is TriggerScheduleInvalidException,
            is TriggerScheduleUnreachableException,
            is TriggerWebhookPathRequiredException,
            is TriggerWebhookPathInvalidException,
            is TriggerWebhookPathTakenException,
            is TriggerWebhookShapeRequiredException,
            is TriggerWebhookAuthFunctionRequiredException,
            is TriggerWebhookAuthFunctionNotBooleanException,
            is TriggerPayloadInvalidException,
            is TriggerNotInCatalogueException,
            is ActionNotInCatalogueException,
            is AttachmentsDisabledException,
            is AttachmentTooLargeException,
            is VariableNameTakenException,
            is VariableSyncedException,
            is VariableSealedException,
            is FileSecretRuleInvalidException,
            is VariableVaultInvalidException,
            is VariableNameInvalidException,
            is VariableValueInvalidException,
            is VariableTypeUnknownException,
            is VariableInUseException,
            is VariableHeldAsCredentialException,
            is VariableSecrecyHeldException,
            is VariableCatalogNameTakenException,
            is VariableCatalogNameInvalidException,
            is VariableCatalogNotEmptyException,
            is ObjectNotInCatalogueException,
            is ActionInUseException,
            is ActionNameTakenException,
            is ActionNameInvalidException,
            is ActionSettingMissingException,
            is ActionHoldsPlaceholderException,
            is ActionHeaderAmbiguousException,
            is ActionHeaderEmptyException,
            is ActionHeaderVariableElsewhereException,
            is ActionSubtypeMismatchException,
            is ActionFailedException,
            is FunctionSignatureMismatchException,
            is FunctionExternallyManagedException,
            is FunctionBuiltInException,
            is FunctionNameTakenException,
            is FunctionNameInvalidException,
            is FunctionParamInvalidException,
            is FunctionSourceInvalidException,
            is FunctionDescriptionTooLongException,
            is FunctionPluginNameHeldException,
            is FunctionPluginNeedsNoWorkspaceException,
            is FunctionArgumentInvalidException,
            is FunctionCodeIncompleteException,
            is FunctionPythonImportsException,
            is FunctionLanguageNeedsCodeException,
            is FunctionImportedStaysTypeScriptException,
            is ImportPythonException,
            is FunctionAnswerFailedException,
            is FunctionObjectRequiredException,
            is RoleNameTakenException,
            is RoleNameInvalidException,
            is UserNameTakenException,
            is UserNameInvalidException,
            is UnknownTimeZoneException,
            is IssueTitleInvalidException,
            is IssueCommentEmptyException,
            is IssueCommentNotYoursException,
            is IssueAttachmentNotYoursException,
            is IssueAssigneeInvalidException,
            is IssueAssigneeKindMissingException,
            is UserExternallyManagedException,
            is PasswordTooShortException,
            is PasswordWrongException,
            is PasswordNotSettableException,
            is TokenNotIssuableException,
            is io.mszymanski.orknux.server.user.TokenMintedByTokenException,
            is io.mszymanski.orknux.server.user.TokenWorkspacesEmptyException,
            is EmailInvalidException,
            is RoleBuiltInException,
            is WorkflowNotPublishedException,
            is RoleInUseException,
            is FunctionInUseException,
            is FunctionImportedException,
            is ImportNameInvalidException,
            is ImportNameTakenException,
            is ImportNotEditableException,
            is ImportCycleException,
            is ConditionNotInCatalogueException,
            is CalledWorkflowNotInWorkspaceException,
            is WorkflowCallsItselfException,
            is WorkflowOutputTakenException,
            is AgentOutputNodeInvalidException,
            /* A decision node's question keys, options and model, refused at save. Issue #577. */
            is DecisionQuestionKeyInvalidException,
            is DecisionQuestionKeyTakenException,
            is DecisionOptionTooLongException,
            is DecisionModelNotInWorkspaceException,
            /* A size, quality or style the node's model does not take, refused at save. Issues #423, #431. */
            is ImageParameterInvalidException,
            /* A preset with no name, a side off the pixel range, or an order that misses one. Issue #431. */
            is ImageSizePresetNameInvalidException,
            is ImageSizePresetSideInvalidException,
            is ImageSizePresetReorderException,
            is GraphInvalidException,
            is WorkflowGraphMovedException,
            is ConditionNameTakenException,
            is ConditionNameInvalidException,
            is ConditionPropertyMismatchException,
            is ConditionCheckMismatchException,
            is ConditionValuesRequiredException,
            is ConditionValueCheckException,
            is ConditionMembersRequiredException,
            is ConditionCycleException,
            is ConditionInUseException,
            is ConditionFunctionRequiredException,
            is ConditionFunctionElsewhereException,
            is ConditionFunctionNotBooleanException,
            is RetentionOutOfRangeException,
            is TaskSweepIntervalOutOfRangeException,
            /*
             * The two plugin bounds an administrator sets. Neither was listed,
             * so a typed zero came back as INTERNAL_ERROR with a correlation
             * id - a sentence saying nothing, about a number the screen itself
             * offered to change.
             */
            is io.mszymanski.orknux.server.attachment.PluginSourceLimitOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.PluginTimeoutOutOfRangeException,
            /*
             * The rounds bound, set from two doors: Admin for the installation
             * and an agent's page for its own. Both refuse the same way, and
             * neither should come back as a correlation id about a number the
             * screen offered to change.
             */
            is io.mszymanski.orknux.server.attachment.ChatRoundsOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ChatRetitleOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ChatTitleSecondsOutOfRangeException,
            /* Sentence completion's four numbers. Issue #649. */
            is io.mszymanski.orknux.server.attachment.CompletionContextTurnsOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.CompletionMaxTokensOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.CompletionTimeoutOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.CompletionPauseOutOfRangeException,
            /* And suggested replies' two of their own. */
            is io.mszymanski.orknux.server.attachment.ReplySuggestionsOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ReplySuggestionsMaxTokensOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.VideoMaxOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.UploadMaxOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ObjectDepthOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ImagePromptOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ImageDrawsOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ImageHarmonizeStrengthOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ImageHarmonizeSizeOutOfRangeException,
            /* The two bounds on an agent's waiting, refused the same way. */
            is io.mszymanski.orknux.server.attachment.SleepSecondsOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.SleepTimesOutOfRangeException,
            /* How many other agents one may ask, set from Admin or a workspace. Issue #380. */
            is io.mszymanski.orknux.server.attachment.SubagentsOutOfRangeException,
            /* And how many of them may be working at once, from Admin or on the agent itself. */
            is io.mszymanski.orknux.server.attachment.SubagentsAtOnceOutOfRangeException,
            /* How many steps of one run may be running at once. Issue #285. */
            is io.mszymanski.orknux.server.attachment.StepsAtOnceOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.CallCheckSecondsOutOfRangeException,
            /* How a step a dead server was in is recovered. Issue #601. */
            is io.mszymanski.orknux.server.attachment.StepHeartbeatOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.StepTimeoutOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.RestartAttemptsOutOfRangeException,
            /* How long the cluster lease lasts. Issue #597. */
            is io.mszymanski.orknux.server.attachment.ClusterLeaseOutOfRangeException,
            /* How many findable tools find_tools names outright. Issue #442. */
            is io.mszymanski.orknux.server.attachment.ToolsNamedOutOfRangeException,
            /* How long a session counts as active after its last line. Issue #448. */
            is io.mszymanski.orknux.server.attachment.ActiveWindowOutOfRangeException,
            /* How long a workspace copy waits for a lock. Issue #581. */
            is io.mszymanski.orknux.server.attachment.CopyLockWaitOutOfRangeException,
            /* The first wait for a rate limit that named none. Issue #608. */
            is io.mszymanski.orknux.server.attachment.RateLimitBackoffOutOfRangeException,
            /* How long a note to self may be. */
            is io.mszymanski.orknux.server.attachment.NoteLengthOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.NoteCountOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ReviewsPerSessionOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.SessionValueSizeOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.EmptyAnswerRetriesOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.UnusableReplyRetriesOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ModelAnswerLimitOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.WritingProgressIntervalOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.WritingForgottenOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ReadingShownAfterOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.WorkflowAutosaveOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.WidgetsPerChatOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.WidgetTimerLimitOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.SessionStoreKeysOutOfRangeException,
            /* The knobs of server updates. Issue #584. */
            is io.mszymanski.orknux.server.attachment.ReleasesKeptOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ReleaseBootAttemptsOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ReleaseFollowOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ReleaseMaxOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ReleaseRestartDelayOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ReleaseDownloadOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ReleaseDownloadAttemptsOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ReleaseDownloadBackoffOutOfRangeException,
            is io.mszymanski.orknux.server.attachment.ReleaseDownloadBackoffMaxOutOfRangeException,
            /* What marks a command in a message; a letter is refused. Issue #381. */
            is io.mszymanski.orknux.server.workspace.CommandMarkerInvalidException,
            /* A usage window whose date was not one; see the model API. */
            is io.mszymanski.orknux.server.model.UsageRangeInvalidException,
            /* A conversation asked to be removed where the operator said no. */
            is io.mszymanski.orknux.server.llm.SessionsNotRemovableException,
            is TaskSweepNotConfigurableException,
            is RevisionNotRestorableException,
            is RevisionComponentGoneException,
            -> ErrorType.BAD_REQUEST

            is AttachmentNotFoundException -> ErrorType.NOT_FOUND
            is VariableNotFoundException, is VariableCatalogNotFoundException -> ErrorType.NOT_FOUND
            is TriggerNotFoundException -> ErrorType.NOT_FOUND
            is ActionNotFoundException, is FunctionNotFoundException -> ErrorType.NOT_FOUND
            is ImportNotFoundException -> ErrorType.NOT_FOUND
            is RoleNotFoundException -> ErrorType.NOT_FOUND
            is UserNotFoundException, is TokenNotFoundException -> ErrorType.NOT_FOUND
            is IssueNotFoundException, is IssueCommentNotFoundException -> ErrorType.NOT_FOUND
            is IssueAttachmentNotFoundException -> ErrorType.NOT_FOUND
            is ConditionNotFoundException -> ErrorType.NOT_FOUND
            is WorkflowNotFoundException -> ErrorType.NOT_FOUND
            is WorkflowPublicationNotFoundException -> ErrorType.NOT_FOUND
            is ComponentRevisionNotFoundException -> ErrorType.NOT_FOUND
            is ImageSizePresetNotFoundException -> ErrorType.NOT_FOUND
            else -> return null
        }

        return refused(exception, errorType, environment)
    }
}
