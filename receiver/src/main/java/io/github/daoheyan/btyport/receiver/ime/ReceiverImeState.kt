package io.github.daoheyan.btyport.receiver.ime

import android.content.ComponentName
import android.content.Context
import android.provider.Settings

object ReceiverImeState {
    fun isCurrent(context: Context): Boolean = ComponentName.unflattenFromString(
        Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.DEFAULT_INPUT_METHOD,
        ).orEmpty(),
    ) == ComponentName(context, BTyPortReceiverImeService::class.java)
}
