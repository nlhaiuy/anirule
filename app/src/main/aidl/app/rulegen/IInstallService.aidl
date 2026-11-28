package app.rulegen;

interface IInstallService {
    // 16777114 是 Shizuku 约定的销毁方法编号
    void destroy() = 16777114;

    String install(in ParcelFileDescriptor apk, long size) = 1;
}
