package com.lody.virtual.client.stub;

import android.annotation.TargetApi;
import android.app.Service;
import android.app.job.IJobService;
import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.Intent;
import android.os.Build;
import android.os.Debug;
import android.os.IBinder;

import com.lody.virtual.client.ipc.VActivityManager;
import com.lody.virtual.helper.utils.VLog;
import com.xdja.zs.BoxProvider;

/**
 * @author Lody
 * <p>
 * This service running on the Server process.
 */
@TargetApi(Build.VERSION_CODES.LOLLIPOP)
public class ShadowJobService extends JobService {

    /**
     * 把框架自带的 IJobService.Stub 包一层 SafeBinder：
     * 高版本系统（A13/A14）新加了 IJobService.onNetworkChanged() 等抽象方法，
     * 系统一调用就会在 :va_core 里抛 AbstractMethodError 把整个虚拟核心打死。
     * 包住之后这类异常只被吞掉记日志，进程不再闪退。
     */
    @Override
    public IBinder onBind(Intent intent) {
        IBinder real = super.onBind(intent);
        return real == null ? null : new SafeBinder(real);
    }

    @Override
    public boolean onStartJob(JobParameters jobParams) {
        try {
            if (BoxProvider.isCurrentSpace()) {
                VLog.d("kk-test", "startJob:" + jobParams.getJobId());
                ShadowJobWorkService.startJob(ShadowJobService.this, jobParams);
            } else {
                VLog.d("kk-test", "cancelJob:" + jobParams.getJobId());
                ShadowJobWorkService.cancelJob(ShadowJobService.this, jobParams);
            }
        } catch (Throwable t) {
            VLog.e("ShadowJobService", "onStartJob failed: %s", VLog.getStackTraceString(t));
        }
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters jobParams) {
        try {
            VLog.d("kk-test", "onStopJob:" + jobParams.getJobId());
            ShadowJobWorkService.stopJob(ShadowJobService.this, jobParams);
        } catch (Throwable t) {
            VLog.e("ShadowJobService", "onStopJob failed: %s", VLog.getStackTraceString(t));
        }
        return true;
    }
}
