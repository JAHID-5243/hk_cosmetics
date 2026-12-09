package com.hongkongcosmetics.delivery

/**
 * HK CONFIG — the ONE place the company server address lives in the
 * native Android code. Swap at go-live (see the repo README): create
 * the company's own Firebase project, paste its Realtime Database URL
 * here, and set the same value in the shared page (HK_FIREBASE_BASE)
 * and in the Swift app (HKConfig.swift).
 *
 * Database layout (identical on Android, iOS, panel and viewer):
 *   fleet/<personId>  — one node per logged-in person, written by the
 *                       native tracking service (see TrackingService)
 *   live/<token>      — customer / personal live-tracking links,
 *                       written natively while a delivery run shares
 *                       them (see LiveShare)
 */
object HKConfig {
    const val FB_BASE = "https://hk-cosmetics-live-default-rtdb.firebaseio.com"
}
