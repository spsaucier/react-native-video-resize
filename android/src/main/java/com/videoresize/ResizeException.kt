package com.videoresize

class ResizeException(val code: String, cause: Throwable? = null) : Exception(code, cause)
