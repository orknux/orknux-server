package io.mszymanski.orknux.server.modules

import graphql.schema.DataFetcher
import graphql.schema.FieldCoordinates
import graphql.schema.GraphQLCodeRegistry
import graphql.schema.GraphQLFieldDefinition
import graphql.schema.GraphQLObjectType
import graphql.schema.GraphQLSchemaElement
import graphql.schema.GraphQLTypeVisitorStub
import graphql.util.TraversalControl
import graphql.util.TraverserContext
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.graphql.autoconfigure.GraphQlSourceBuilderCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.graphql.execution.SelfDescribingDataFetcher
import org.springframework.util.ClassUtils
import java.util.concurrent.ConcurrentHashMap

/**
 * Which GraphQL doors each module owns, as the schema was built: `Query.feedSources`,
 * `Mutation.addFeedSource`. What the `modules` query reports under `doors`, and
 * what a module deployed on its own would take with it.
 */
class ModuleDoorBook {
    private val doors = ConcurrentHashMap<OrknuxModule, MutableSet<String>>()

    internal fun add(module: OrknuxModule, door: String) {
        doors.computeIfAbsent(module) { ConcurrentHashMap.newKeySet() }.add(door)
    }

    fun of(module: OrknuxModule): List<String> = doors[module].orEmpty().sorted()
}

/**
 * Puts every query, mutation and subscription of a [ModuleDoor] controller
 * behind its module's switch, once, when the schema is built, and writes each
 * one down in the [ModuleDoorBook].
 *
 * A type visitor rather than a line in each resolver: there are a hundred-odd
 * of them across the switchable modules, a line in each is a line somebody
 * adding the hundred-and-first forgets, and the annotation on the class cannot
 * be forgotten that way. Registered before Spring's own context decorator -
 * which Spring appends after every visitor it is given - so the check runs
 * inside the restored request context and sees who is asking, as the resolver
 * does.
 */
@Configuration(proxyBeanMethods = false)
class ModuleDoors {

    @Bean
    fun moduleDoorBook(): ModuleDoorBook = ModuleDoorBook()

    @Bean
    fun moduleDoorsCustomizer(switches: ObjectProvider<ModuleSwitches>, book: ModuleDoorBook): GraphQlSourceBuilderCustomizer =
        GraphQlSourceBuilderCustomizer { builder -> builder.typeVisitors(listOf(Visitor(switches, book))) }

    private class Visitor(
        private val switches: ObjectProvider<ModuleSwitches>,
        private val book: ModuleDoorBook,
    ) : GraphQLTypeVisitorStub() {

        override fun visitGraphQLFieldDefinition(
            field: GraphQLFieldDefinition,
            context: TraverserContext<GraphQLSchemaElement>,
        ): TraversalControl {
            val parent = context.parentNode as? GraphQLObjectType ?: return TraversalControl.CONTINUE
            if (parent.name !in ROOTS) return TraversalControl.CONTINUE
            val registry = context.getVarFromParents(GraphQLCodeRegistry.Builder::class.java) ?: return TraversalControl.CONTINUE
            val coordinates = FieldCoordinates.coordinates(parent, field)
            val fetcher = registry.getDataFetcher(coordinates, field)
            val method = (fetcher as? SelfDescribingDataFetcher<*>)?.let { runCatching { it.asMethod() }.getOrNull() }
                ?: return TraversalControl.CONTINUE
            val door = AnnotatedElementUtils.findMergedAnnotation(ClassUtils.getUserClass(method.declaringClass), ModuleDoor::class.java)
                ?: return TraversalControl.CONTINUE
            val module = door.module
            book.add(module, "${parent.name}.${field.name}")
            registry.dataFetcher(
                coordinates,
                DataFetcher { environment ->
                    switches.getObject().require(module)
                    fetcher.get(environment)
                },
            )
            return TraversalControl.CONTINUE
        }
    }

    private companion object {
        val ROOTS = setOf("Query", "Mutation", "Subscription")
    }
}
