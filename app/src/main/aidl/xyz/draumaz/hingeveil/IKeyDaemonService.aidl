package xyz.draumaz.hingeveil;

import xyz.draumaz.hingeveil.IKeyDaemonCallback;

interface IKeyDaemonService {
    void destroy() = 16777114;
    void start(in byte[] binary, String path, IKeyDaemonCallback callback) = 1;
    void sendLine(String line) = 2;
    void stop() = 3;
}
