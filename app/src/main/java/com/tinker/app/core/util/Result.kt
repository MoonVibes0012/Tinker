package com.tinker.app.core.util

/** Hasil operasi yang bisa gagal tanpa melempar exception (dipakai rev B/C). */
sealed interface Result<out T> {
    data class Success<T>(val data: T) : Result<T>
    data class Error(val message: String, val cause: Throwable? = null) : Result<Nothing>
}
