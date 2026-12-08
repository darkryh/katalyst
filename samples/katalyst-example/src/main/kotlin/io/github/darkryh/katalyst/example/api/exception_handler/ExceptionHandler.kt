package io.github.darkryh.katalyst.example.api.exception_handler

import io.github.darkryh.katalyst.example.api.dto.ErrorResponse
import io.github.darkryh.katalyst.example.domain.exception.UserExampleValidationException
import io.github.darkryh.katalyst.ktor.builder.katalystExceptionHandler
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.response.*
import io.ktor.util.logging.*

/**
 * Exception Handlers
 *
 * Automatically discovered and installed by Katalyst framework.
 * Demonstrates typed exception handling with katalystExceptionHandler DSL.
 *
 * **Automatic Features:**
 * - Discovers exception handler functions via katalystExceptionHandler DSL
 * - Automatically installs handlers into the application
 * - Type-safe exception matching
 * - Standardized error responses
 * - No manual handler registration needed
 *
 * **How It Works:**
 * 1. Framework scans packages and finds this function
 * 2. katalystExceptionHandler DSL registers all exception types
 * 3. When an exception is thrown in a route handler:
 *    - Framework checks if handler exists for that exception type
 *    - If found, calls the handler to generate response
 *    - If not found, falls back to default Ktor behavior
 * 4. Response is automatically sent to client
 *
 * **Usage in Service/Route:**
 * ```kotlin
 * post("/users") {
 *     val service = call.inject<UserService>()
 *     // If service.createUser throws UserExampleValidationException,
 *     // it will be caught and handled by exceptionHandlers()
 *     val user = service.createUser(request)
 *     call.respond(user)
 * }
 * ```
 *
 * **Best Practices:**
 * - Create specific exception types for different error cases
 * - Use appropriate HTTP status codes (400, 404, 500, etc.)
 * - Include helpful error messages
 * - Log important errors for debugging
 * - Consider client API contracts when designing responses
 */
fun Application.exceptionHandlers() = katalystExceptionHandler {
    val logger = KtorSimpleLogger("ExceptionHandler")

    /**
     * Handles validation errors
     *
     * Demonstrates: Custom business exception handling
     * Status Code: 400 Bad Request (client error - invalid input)
     *
     * Example triggers:
     * - Email validation failed
     * - Required field missing
     * - Format validation failed
     */
    exception<UserExampleValidationException> { call, exception ->
        logger.warn("Validation error: ${exception.message}")
        call.respond(
            HttpStatusCode.BadRequest,
            ErrorResponse(
                error = "VALIDATION_ERROR",
                message = exception.message,
                timestamp = System.currentTimeMillis()
            )
        )
    }

    /**
     * Handles unreadable request bodies
     *
     * Demonstrates: mapping Ktor's `call.receive<T>()` failures to a client error
     * Status Code: 400 Bad Request
     *
     * Ktor wraps malformed JSON and missing required fields in a [BadRequestException]
     * (`CannotTransformContentToTypeException` / `ContentTransformationException`). The most
     * specific handler wins regardless of declaration order, so this takes precedence over the
     * catch-all below. The raw exception text is logged, never returned to the client.
     */
    exception<BadRequestException> { call, exception ->
        logger.warn("Bad request body: ${exception.message}")
        call.respond(
            HttpStatusCode.BadRequest,
            ErrorResponse(
                error = "BAD_REQUEST",
                message = "Malformed or incomplete request body",
                timestamp = System.currentTimeMillis()
            )
        )
    }

    /**
     * Fallback handler for unexpected exceptions
     *
     * Demonstrates: Generic exception handling
     * Status Code: 500 Internal Server Error (server error)
     *
     * Catches all unhandled exceptions and returns generic error message
     * Details are logged for debugging but not exposed to client
     */
    exception<Exception> { call, exception ->
        logger.error("Unexpected exception: ${exception.message}", exception)
        call.respond(
            HttpStatusCode.InternalServerError,
            ErrorResponse(
                error = "INTERNAL_SERVER_ERROR",
                message = "An unexpected error occurred. Please try again later.",
                timestamp = System.currentTimeMillis()
            )
        )
    }
}