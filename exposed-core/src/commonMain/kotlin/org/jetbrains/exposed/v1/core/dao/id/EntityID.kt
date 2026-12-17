package org.jetbrains.exposed.v1.core.dao.id

/**
 * Class representing a wrapper for a stored identity value of type [T].
 *
 * The class constructor could be useful, for example, if needing to manually provide an identity value to a column
 * default function or when manually inserting into identity columns using any DSL insert function.
 *
 * @param table The [IdTable] that stores the identity value.
 * @param id The value of type [T] to store.
 * @sample org.jetbrains.exposed.v1.tests.shared.entities.EntityTestsData.YTable
 * @sample org.jetbrains.exposed.v1.tests.shared.dml.InsertTests.testInsertWithPredefinedId
 */
open class EntityID<T : Any> protected constructor(val table: IdTable<T>, id: T?) {
    constructor(id: T, table: IdTable<T>) : this(table, id)

    @Suppress("VariableNaming")
    var _value: Any? = id

    /** The identity value of type [T] wrapped by this [EntityID] instance. */
    val value: T
        get() {
            var current = _value
            if (current == null) {
                invokeOnNoValue()
                current = _value
                check(current != null) { "Entity must be inserted" }
            }

            @Suppress("UNCHECKED_CAST")
            return current as T
        }

    /** Performs steps when the internal [_value] is accessed without first being initialized. */
    protected open fun invokeOnNoValue() {}

    override fun toString() = value.toString()

    override fun hashCode() = value.hashCode()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EntityID<*>) return false
        val current = _value
        val otherVal = other._value
        if (current == null || otherVal == null) return false

        return otherVal == current && other.table == table
    }
}
