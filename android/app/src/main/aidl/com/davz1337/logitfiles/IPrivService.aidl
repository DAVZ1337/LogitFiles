package com.davz1337.logitfiles;

// Servicio privilegiado (UserService de Shizuku) de LogitFiles.
interface IPrivService {
    // Código de transacción que espera el servidor de Shizuku para destruir.
    void destroy() = 16777114;
    // Ejecuta un comando shell y devuelve "código\nlongitud" (-999 = timeout).
    // La salida se lee después por trozos con readOutput.
    String exec(String command, long timeoutMs) = 1;
    // Trozo de la última salida desde `offset` (Binder admite 1 MB en total).
    String readOutput(int offset) = 2;
    // Mata el comando en curso y sus hijos.
    void cancel() = 3;
}
