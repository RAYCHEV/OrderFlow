package com.thexcoder.orderflow

import android.app.Application
import com.thexcoder.orderflow.data.AppRepository
import com.thexcoder.orderflow.data.PhotoProcessing

class OrderFlowApplication : Application() {
    val repository: AppRepository by lazy { AppRepository(this) }
    val photoProcessing: PhotoProcessing by lazy { PhotoProcessing(this, repository.photos) }
}
