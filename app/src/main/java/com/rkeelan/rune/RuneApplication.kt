package com.rkeelan.rune

import android.app.Application
import com.rkeelan.rune.data.SnippetRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class RuneApplication : Application() {

    val repository: SnippetRepository by lazy {
        SnippetRepository.getInstance(this)
    }

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        applicationScope.launch {
            repository.loadSnippets()
        }
    }
}
