
package ru.usedesk.common_sdk.entity.exceptions

abstract class UsedeskException : RuntimeException {

    constructor()

    constructor(message: String?) : super(message)
}
