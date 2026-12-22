package dev.antite.operations

interface DatabaseActions<D, R> {
    fun open(): D
    fun perform(database: D): R
    fun publish(result: R): R
    fun finish(result: R): R = result
    fun rollbackIfActive()
}

fun <D, R> DatabaseActions<D, R>.runDatabase(name: String, stages: Stages = Stages()): R =
    stages.step(name) {
        try {
            runDatabasePlan(stages)
        } finally {
            rollbackIfActive()
        }
    }
