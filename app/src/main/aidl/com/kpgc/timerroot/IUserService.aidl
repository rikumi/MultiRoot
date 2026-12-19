package com.kpgc.timerroot;

interface IUserService {
    void destroy() = 16777114;
    void exit() = 1;
    String install(String apkPath) = 2;
    String info() = 9;
    String rebootDevice() = 10;
    String runDw(String managerPackage, String managerLib) = 11;
    String readDwLog() = 12;
    boolean dwAlive() = 13;
}
