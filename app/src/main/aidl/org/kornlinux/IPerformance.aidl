package org.kornlinux;

/** Les seules actions que KornLinux confie à Shizuku. Chacune rend null, ou le message d'erreur. */
interface IPerformance {
    /** Numéro imposé par Shizuku. */
    void destroy() = 16777114;
    String closeApps() = 1;
    String liftProcessLimit(boolean lifted) = 2;
}
