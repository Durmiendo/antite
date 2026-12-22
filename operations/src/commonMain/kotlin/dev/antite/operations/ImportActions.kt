package dev.antite.operations

internal interface ImportActions<Prepared, Copied, Synced, Verified, Published, Result> {
    fun inspect(): Prepared
    fun copy(input: Prepared): Copied
    fun sync(input: Copied): Synced
    fun verify(input: Synced): Verified
    fun publish(input: Verified): Published
    fun finish(input: Published): Result
}
