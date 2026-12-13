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
            is FeedListNotFoundException,
            -> ErrorType.NOT_FOUND
            is FeedSourceReadOnlyException, is FeedListReadOnlyException -> ErrorType.FORBIDDEN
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
            is FeedListDefaultException,
            is FeedListInvalidException,
            is FeedNotAnEpisodeException,
            -> ErrorType.BAD_REQUEST
            else -> return null
        }
        return refused(exception, errorType, environment)
    }
}
