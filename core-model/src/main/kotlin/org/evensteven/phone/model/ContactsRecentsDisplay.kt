package org.evensteven.phone.model

enum class ContactListStyle { PERSON, NUMBER }
enum class ContactSortBy { FIRST_NAME, LAST_NAME }
enum class ContactNameFormat { FIRST_NAME_FIRST, LAST_NAME_FIRST }
enum class GroupRepeatCalls { ON, OFF }

data class ContactsRecentsDisplaySettings(
    val contactListStyle: ContactListStyle = ContactListStyle.PERSON,
    val sortContactsBy: ContactSortBy = ContactSortBy.FIRST_NAME,
    val nameFormat: ContactNameFormat = ContactNameFormat.FIRST_NAME_FIRST,
    val groupRepeatCalls: GroupRepeatCalls = GroupRepeatCalls.ON
)
