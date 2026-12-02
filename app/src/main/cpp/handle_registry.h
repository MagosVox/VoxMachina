/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

#ifndef HANDLE_REGISTRY_H
#define HANDLE_REGISTRY_H

/**
 * HandleRegistry<T> — thread-safe JNI handle lifecycle registry.
 *
 * Maps opaque IDs to mutex-protected control entries rather than passing the raw
 * reinterpret_cast<jlong>(ptr). Guarantees:
 *   1. No use-after-free: Destroy blocks until all in-flight Acquire guards release.
 *   2. No double-free: Destroy is idempotent (returns false on second call).
 *   3. Graceful stale-handle rejection: Acquire on a destroyed ID returns nullptr.
 *
 * Header-only because two separate .so files (voxmachina_secundus_transport
 * for FLAC/DSD, voxmachina_ffmpeg for FFmpeg) both need it. Each .so gets
 * its own static registry instance per template instantiation — cross-.so
 * handle ID collision is impossible since FLAC/DSD and FFmpeg handles pass
 * through separate Kotlin bridge classes.
 *
 * Entry lifetime: entries are stored as shared_ptr<Entry>. Acquire copies the
 * shared_ptr under registry_mutex_ before releasing it. This keeps the Entry
 * alive even after Destroy erases it from the map. The Entry is freed only
 * when the last shared_ptr drops — after both Destroy's local copy AND any
 * concurrent Acquire's Guard have been destroyed.
 *
 * Performance: registry_mutex_ is held only for map lookup (O(1), ~50ns).
 * Decode operations are serialized only by the per-entry mutex, which is
 * uncontended in normal single-threaded-producer operation. Total overhead
 * per JNI call: ~100-150ns (two uncontended CAS pairs + map lookup).
 */

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <unordered_map>

namespace voxmachina {

template<typename T>
class HandleRegistry {
private:
    struct Entry {
        std::mutex mutex_;
        T* decoder_;
        bool alive_;

        explicit Entry(T* ptr) : decoder_(ptr), alive_(true) {}
    };

public:
    /**
     * RAII guard returned by Acquire(). Holds the entry's mutex lock and a
     * shared_ptr to the Entry (preventing Entry destruction). get() returns
     * the decoder pointer, or nullptr if the handle was dead/not found.
     */
    class Guard {
    public:
        Guard() : decoder_(nullptr) {}

        Guard(std::shared_ptr<Entry> entry, std::unique_lock<std::mutex> lock, T* decoder)
            : entry_(std::move(entry)), lock_(std::move(lock)), decoder_(decoder) {}

        Guard(Guard&&) = default;
        Guard& operator=(Guard&&) = default;
        Guard(const Guard&) = delete;
        Guard& operator=(const Guard&) = delete;

        /** Returns the decoder pointer, or nullptr if handle was dead/not found. */
        T* get() const { return decoder_; }

    private:
        std::shared_ptr<Entry> entry_;
        std::unique_lock<std::mutex> lock_;
        T* decoder_;
    };

    HandleRegistry() = default;
    ~HandleRegistry() = default;

    HandleRegistry(const HandleRegistry&) = delete;
    HandleRegistry& operator=(const HandleRegistry&) = delete;

    /**
     * Register a decoder and return an opaque handle ID (> 0).
     * The registry takes ownership of the decoder pointer for lifecycle purposes.
     * Thread-safe.
     */
    int64_t Register(T* ptr) {
        if (!ptr) return 0;
        int64_t id = next_id_.fetch_add(1, std::memory_order_relaxed);
        auto entry = std::make_shared<Entry>(ptr);
        {
            std::lock_guard<std::mutex> lock(registry_mutex_);
            entries_[id] = std::move(entry);
        }
        return id;
    }

    /**
     * Acquire a guard for the given handle ID. The guard holds the entry's
     * mutex lock, preventing concurrent Destroy from freeing the decoder.
     *
     * Returns a Guard where get() == nullptr if the ID is not found or the
     * handle has already been destroyed. Thread-safe.
     */
    Guard Acquire(int64_t id) {
        std::shared_ptr<Entry> entry;
        {
            std::lock_guard<std::mutex> lock(registry_mutex_);
            auto it = entries_.find(id);
            if (it == entries_.end()) {
                return Guard();
            }
            entry = it->second;
        }
        // Registry mutex released. Entry stays alive via our shared_ptr copy.
        std::unique_lock<std::mutex> entry_lock(entry->mutex_);
        if (!entry->alive_) {
            return Guard();
        }
        // Capture decoder pointer BEFORE moving entry — argument evaluation
        // order is unspecified in C++; std::move(entry) may execute first,
        // leaving entry as a null shared_ptr before entry->decoder_ is read.
        T* decoder = entry->decoder_;
        return Guard(std::move(entry), std::move(entry_lock), decoder);
    }

    /**
     * Destroy the decoder for the given handle ID.
     *
     * Removes the entry from the map (no new Acquire can find it), then
     * acquires the entry mutex (blocking until any in-flight Acquire guard
     * releases), then deletes the decoder.
     *
     * Idempotent: returns false if the ID was not found. Thread-safe.
     */
    bool Destroy(int64_t id) {
        std::shared_ptr<Entry> entry;
        {
            std::lock_guard<std::mutex> lock(registry_mutex_);
            auto it = entries_.find(id);
            if (it == entries_.end()) {
                return false;
            }
            entry = std::move(it->second);
            entries_.erase(it);
        }
        // Registry mutex released. No new Acquire can find this entry.
        // Block until any in-flight Acquire guard releases the entry mutex.
        {
            std::lock_guard<std::mutex> entry_lock(entry->mutex_);
            if (entry->alive_) {
                entry->alive_ = false;
                delete entry->decoder_;
                entry->decoder_ = nullptr;
            }
        }
        // Entry struct freed when last shared_ptr drops (our local + any Guard).
        return true;
    }

private:
    std::mutex registry_mutex_;
    std::unordered_map<int64_t, std::shared_ptr<Entry>> entries_;
    std::atomic<int64_t> next_id_{1};
};

}  // namespace voxmachina

#endif  // HANDLE_REGISTRY_H
