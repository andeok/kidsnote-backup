package com.personal.bebesync.domain.engine

fun interface StorageSpaceProvider {
    fun getAvailableBytes(): Long
}
