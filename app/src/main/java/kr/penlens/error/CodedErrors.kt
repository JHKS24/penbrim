package kr.penlens.error

import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract

private fun texts(arguments: Array<out Any?>) = arguments.map { it.toString() }

open class CodedIOException(line: ErrorLine, cause: Throwable? = null) : IOException(line.korean, cause), Coded {
    constructor(code: ErrorCode, vararg arguments: Any?, cause: Throwable? = null) : this(ErrorLine(code, texts(arguments)), cause)
    final override val errorCode = line.code
    final override val errorArguments = line.arguments
    final override val errorSuffix = line.suffix
    final override val errorForeign = line.foreign
}

class CodedFileNotFoundException(code: ErrorCode, vararg arguments: Any?) : FileNotFoundException(ErrorText.korean(code, texts(arguments))), Coded {
    override val errorCode = code
    override val errorArguments = texts(arguments)
}

class CodedEOFException(code: ErrorCode, vararg arguments: Any?) : EOFException(ErrorText.korean(code, texts(arguments))), Coded {
    override val errorCode = code
    override val errorArguments = texts(arguments)
}

class CodedSocketTimeoutException(code: ErrorCode, vararg arguments: Any?) : SocketTimeoutException(ErrorText.korean(code, texts(arguments))), Coded {
    override val errorCode = code
    override val errorArguments = texts(arguments)
}

class CodedCancellationException(code: ErrorCode, vararg arguments: Any?) : CancellationException(ErrorText.korean(code, texts(arguments))), Coded {
    override val errorCode = code
    override val errorArguments = texts(arguments)
}

class CodedIllegalStateException(code: ErrorCode, vararg arguments: Any?, cause: Throwable? = null) :
    IllegalStateException(ErrorText.korean(code, texts(arguments)), cause), Coded {
    override val errorCode = code
    override val errorArguments = texts(arguments)
}

class CodedIllegalArgumentException(code: ErrorCode, vararg arguments: Any?, cause: Throwable? = null) :
    IllegalArgumentException(ErrorText.korean(code, texts(arguments)), cause), Coded {
    override val errorCode = code
    override val errorArguments = texts(arguments)
}

@OptIn(ExperimentalContracts::class)
fun requireCoded(value: Boolean, code: ErrorCode, vararg arguments: Any?) {
    contract { returns() implies value }
    if (!value) throw CodedIllegalArgumentException(code, *arguments)
}

@OptIn(ExperimentalContracts::class)
fun checkCoded(value: Boolean, code: ErrorCode, vararg arguments: Any?) {
    contract { returns() implies value }
    if (!value) throw CodedIllegalStateException(code, *arguments)
}

fun codedError(code: ErrorCode, vararg arguments: Any?): Nothing = throw CodedIllegalStateException(code, *arguments)
