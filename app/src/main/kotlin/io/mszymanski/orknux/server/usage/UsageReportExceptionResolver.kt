package io.mszymanski.orknux.server.usage

import graphql.GraphQLError
import graphql.schema.DataFetchingEnvironment
import io.mszymanski.orknux.server.graphql.refused
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter
import org.springframework.graphql.execution.ErrorType
import org.springframework.stereotype.Component

/** What Admin > Reports refuses: a filter it cannot apply. */
@Component
class UsageReportExceptionResolver : DataFetcherExceptionResolverAdapter() {
    override fun resolveToSingleError(exception: Throwable, environment: DataFetchingEnvironment): GraphQLError? =
        when (exception) {
            is ModelPatternInvalidException,
            is ModelPatternTooSlowException,
            -> refused(exception, ErrorType.BAD_REQUEST, environment)

            else -> null
        }
}
