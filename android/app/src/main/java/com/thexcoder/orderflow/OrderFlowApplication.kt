package com.thexcoder.orderflow

import android.app.Application
import com.thexcoder.orderflow.data.AppRepository
import com.thexcoder.orderflow.data.PhotoProcessing
import com.thexcoder.orderflow.dataverse.DataverseSettings

class OrderFlowApplication : Application() {
    val repository: AppRepository by lazy { AppRepository(this) }
    val photoProcessing: PhotoProcessing by lazy { PhotoProcessing(this, repository.photos) }
    internal val dataverseSettings by lazy { DataverseSettings(this) }
}
