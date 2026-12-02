package com.lody.virtual.client.stub;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import com.lody.virtual.helper.utils.VLog;

/**
 * 兜底 Binder：把目标 binder 的所有事务转发出去，但任何 Throwable（典型是高版本系统新增的
 * 接口方法导致的 java.lang.AbstractMethodError）都在这里被吞掉并写日志。
 *
 * 背景：Android 14 的 IJobService 多了 onNetworkChanged()、IJobCallback 多了
 * handleAbandonedJob()，而我们这套 VA 的 Stub 是按低版本接口编译的，系统一调用就会在
 * :va_core 的 binder 线程里抛 AbstractMethodError，整个虚拟核心进程直接死掉，
 * 表现为「分身跑一会儿突然闪退」。包一层之后最多丢一次 job 回调，进程不会再死。
 */
public class SafeBinder extends Binder {

    private static final String TAG = "SafeBinder";
    private final IBinder target;

    public SafeBinder(IBinder target) {
        this.target = target;
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        try {
            return target.transact(code, data, reply, flags);
        } catch (Throwable t) {
            VLog.e(TAG, "swallowed transact code=%d: %s", code, VLog.getStackTraceString(t));
            return true;
        }
    }
}
