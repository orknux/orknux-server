package io.mszymanski.orknux.server.personal

import graphql.GraphQLError
import graphql.schema.DataFetchingEnvironment
import io.mszymanski.orknux.server.graphql.refused
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter
import org.springframework.graphql.execution.ErrorType
import org.springframework.stereotype.Component

/** What Orknux Personal refuses, as GraphQL errors with a code a client can translate. */
@Component
class PersonalExceptionResolver : DataFetcherExceptionResolverAdapter() {
    override fun resolveToSingleError(exception: Throwable, environment: DataFetchingEnvironment): GraphQLError? = when (exception) {
        is PersonalMcpServerRefusedException -> refused(exception, ErrorType.BAD_REQUEST, environment)
        else -> null
    }
}
