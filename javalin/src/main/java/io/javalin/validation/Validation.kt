/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */

package io.javalin.validation

import io.javalin.config.JavalinState
import io.javalin.config.Key
import io.javalin.config.ValidationConfig
import io.javalin.http.HttpStatus
import io.javalin.util.JavalinException
import io.javalin.util.JavalinLogger
import java.lang.Enum.valueOf as enumValueOf

class MissingConverterException(val className: String) : JavalinException("No converter registered for class: $className")

class Validation(private val validationConfig: ValidationConfig = ValidationConfig()) {

    private fun <T> convertValue(clazz: Class<T>, value: String?): T {
        val converter = validationConfig.converters[clazz]
            ?: if (clazz.isEnum) { str -> enumValueOf(clazz as Class<out Enum<*>>, str) } else null
            ?: throw MissingConverterException(clazz.name)
        @Suppress("UNCHECKED_CAST")
        return (if (value != null) converter.invoke(value) else null) as T
    }

    private fun <T> supportsClass(clazz: Class<T>) = validationConfig.converters[clazz] != null || clazz.isEnum

    fun <T> validator(fieldName: String, clazz: Class<T>, value: String?): Validator<T?> {
        if (!supportsClass(clazz)) {
            JavalinLogger.info("Can't convert to ${clazz.name}. Register a converter using config.validation.registerConverter().")
            throw MissingConverterException(clazz.name)
        }
        return Validator(Params(fieldName, clazz, value) { convertValue(clazz, value) })
    }

    fun <T> validator(fieldName: String, typedValue: T?): Validator<T?> =
         Validator(Params(fieldName, null, null, typedValue) { null })
    internal fun <T : Any> listValidator(fieldName: String, clazz: Class<T>, values: List<String>): Validator<List<T>?> {
        val items = values.map { validator(fieldName, clazz, it) }

        return Validator<List<T>?>(Params(fieldName) {
            items.map { it.get() }
        }).also { it.stringValues = values }
    }
    companion object {
        @JvmField
        val ValidationKey = Key<Validation>("javalin-validation")

        @JvmStatic
        fun collectErrors(vararg validators: Validator<*>) = collectErrors(validators.toList())

        @JvmStatic
        fun collectErrors(validators: Iterable<Validator<*>>): Map<String, List<ValidationError<out Any?>>> =
            validators.flatMap { it.errors().entries }.associate { it.key to it.value }

        @JvmStatic
        fun addValidationExceptionMapper(cfg: JavalinState) {
            cfg.internalRouter.addHttpExceptionHandler(ValidationException::class.java) { e, ctx ->
                ctx.json(e.errors).status(HttpStatus.BAD_REQUEST)
            }
        }
    }

}

fun Iterable<Validator<*>>.collectErrors(): Map<String, List<ValidationError<out Any?>>> =
    Validation.collectErrors(this)
