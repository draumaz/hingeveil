package xyz.draumaz.hingeveil;

interface IKeyDaemonCallback {
    void onLine(String line);
    void onExit(int code);
}
