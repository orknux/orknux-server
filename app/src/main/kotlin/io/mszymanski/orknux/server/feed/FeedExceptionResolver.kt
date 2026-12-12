package io.mszymanski.orknux.server.feed

import graphql.GraphQLError
import graphql.schema.DataFetchingEnvironment
import io.mszymanski.orknux.server.graphql.refused
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter
import org.springframework.graphql.execution.ErrorType
import org.springframework.stereotype.Component

@Component
class FeedExceptionResolver : DataFetcherExceptionResolverAdapter() {

    override fun resolveToSingleError(exception: Throwable, environment: DataFetchingEnvironment): GraphQLError? {
        val errorType = when (exception) {
            is FeedSourceNotFoundException,
            is FeedItemNotFoundException,
            is FeedWorkflowNotFoundException,
            -> ErrorType.NOT_FOUND
            is FeedSourceInvalidException,
            is FeedSourceTakenException,
            is FeedUnreadableException,
            is FeedSummaryAnswererInvalidException,
            is FeedSummaryFailedException,
            is FeedSummaryNothingException,
            is FeedOpmlInvalidException,
            is FeedOpmlTooLargeException,
            is FeedOpmlTooManyException,
            is FeedCatalogUnavailableException,
            is FeedSearchUnavailableException,
            is FediverseRefusedException,
            is FeedRedditRetiredException,
            -> ErrorType.BAD_REQUEST
            else -> return null
        }
        return refused(exception, errorType, environment)
    }
}
