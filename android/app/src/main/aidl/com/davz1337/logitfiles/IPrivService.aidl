package com.davz1337.logitfiles;

// Servicio privilegiado (UserService de Shizuku) de LogitFiles.
interface IPrivService {
    // Código de transacción que espera el servidor de Shizuku para destruir.
    void destroy() = 16777114;
    // Ejecuta un comando shell y devuelve "código\nsalida" (-999 = timeout).
    String exec(String command, long timeoutMs) = 1;
}
