package app.stilodiag

import android.app.Application

class StiloApp : Application() {
    val controller by lazy { Controller(this) }
}
