package com.example.kollcall

import android.content.Context
import android.provider.ContactsContract

object ContactsRepository {

    fun loadContacts(context: Context): List<Contact> {
        val contacts = mutableListOf<Contact>()
        val seenNames = HashSet<String>()

        val cursor = context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            ),
            null,
            null,
            null
        )

        cursor?.use {
            val nameIndex = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numberIndex = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            if (nameIndex < 0 || numberIndex < 0) return@use

            while (it.moveToNext()) {
                val name = it.getString(nameIndex)?.trim().orEmpty()
                val number = it.getString(numberIndex)?.trim().orEmpty()
                if (name.isEmpty() || number.isEmpty()) continue
                if (seenNames.add(name)) {
                    contacts.add(Contact(name, number))
                }
            }
        }

        return contacts
    }
}
