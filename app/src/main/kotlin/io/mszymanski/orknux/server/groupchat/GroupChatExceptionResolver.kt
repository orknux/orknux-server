package io.mszymanski.orknux.server.groupchat

import graphql.GraphQLError
import graphql.schema.DataFetchingEnvironment
import io.mszymanski.orknux.server.graphql.refused
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter
import org.springframework.graphql.execution.ErrorType
import org.springframework.stereotype.Component

/** A group chat's refusals, each said in English and as a code the interface translates. */
@Component
class GroupChatExceptionResolver : DataFetcherExceptionResolverAdapter() {

    override fun resolveToSingleError(exception: Throwable, environment: DataFetchingEnvironment): GraphQLError? {
        val errorType = when (exception) {
            is GroupChatTitleInvalidException,
            is GroupChatMessageEmptyException,
            is GroupChatReactionInvalidException,
            is GroupChatPersonUnknownException,
            is GroupChatAgentUnusableException,
            is GroupChatLastPersonException,
            is GroupChatsShownInvalidException,
            is DirectChatWithYourselfException,
            is DirectChatPeopleFixedException,
            is DirectChatNotRenamableException,
            is DirectChatNoThreadsException,
            is GroupChatMessageDeletedException,
            -> ErrorType.BAD_REQUEST

            is GroupChatNotDeletableException,
            is DirectChatNotDeletableException,
            is GroupChatMessageNotEditableException,
            is GroupChatMessageNotDeletableException,
            -> ErrorType.FORBIDDEN

            is GroupChatNotFoundException,
            is GroupChatMemberNotFoundException,
            is GroupChatMessageNotFoundException,
            -> ErrorType.NOT_FOUND

            else -> return null
        }
        return refused(exception, errorType, environment)
    }
}
