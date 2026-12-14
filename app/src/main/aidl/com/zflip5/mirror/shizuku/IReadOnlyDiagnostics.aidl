package com.zflip5.mirror.shizuku;

interface IReadOnlyDiagnostics {
    void destroy() = 16777114;
    String collectReadOnlyDiagnostics() = 1;
}
