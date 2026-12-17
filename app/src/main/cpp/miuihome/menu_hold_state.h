#pragma once

#include <math.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

namespace unihook::miuihome {

struct MenuTaskInfo {
    char package_name[256]{};
    int32_t task_id = -1;
    int32_t user_id = 0;

    bool operator==(const MenuTaskInfo &other) const {
        return task_id == other.task_id && user_id == other.user_id &&
               strcmp(package_name, other.package_name) == 0;
    }
};

// Tracks touch displacement on the input/main thread so sliding > kMaxMovePx cancels a pending
// long-press hold before the 400ms threshold fires.
class MotionMoveGuard {
  public:
    static constexpr int32_t kActionDown = 0;
    static constexpr int32_t kActionUp = 1;
    static constexpr int32_t kActionMove = 2;
    static constexpr int32_t kActionCancel = 3;
    static constexpr int32_t kActionPointerDown = 5;
    static constexpr int64_t kLongPressThresholdMs = 400;
    static constexpr float kMaxMovePx = 64.0f;

    struct Result {
        bool started_new_touch = false;
        bool cancelled_current = false;
        uint64_t epoch = 0;
    };

    Result onMotionEvent(int32_t action_masked, size_t pointer_count, int64_t down_ms,
                         int64_t event_ms, float x, float y) {
        Result res{};
        if (action_masked == kActionDown) {
            epoch_ = ++next_epoch_;
            res.started_new_touch = true;
            res.epoch = epoch_;
            if (!isfinite(x) || !isfinite(y) || pointer_count > 1) {
                active_ = false;
                cancelled_ = true;
                res.cancelled_current = true;
                return res;
            }
            active_ = true;
            cancelled_ = false;
            start_x_ = last_x_ = x;
            start_y_ = last_y_ = y;
            path_distance_ = 0.0f;
            return res;
        }

        res.epoch = epoch_;
        if (action_masked == kActionCancel || action_masked == kActionPointerDown) {
            active_ = false;
            cancelled_ = true;
            res.cancelled_current = true;
            return res;
        }

        if (!active_ || cancelled_) return res;

        if (pointer_count > 1 || !isfinite(x) || !isfinite(y)) {
            active_ = false;
            cancelled_ = true;
            res.cancelled_current = true;
            return res;
        }

        if (action_masked == kActionMove || action_masked == kActionUp) {
            const float step_dx = x - last_x_;
            const float step_dy = y - last_y_;
            path_distance_ += sqrtf(step_dx * step_dx + step_dy * step_dy);
            last_x_ = x;
            last_y_ = y;

            const float total_dx = x - start_x_;
            const float total_dy = y - start_y_;
            const float displacement = sqrtf(total_dx * total_dx + total_dy * total_dy);
            if (displacement > kMaxMovePx || path_distance_ > kMaxMovePx * 1.5f) {
                active_ = false;
                cancelled_ = true;
                res.cancelled_current = true;
                return res;
            }
        }

        if (action_masked == kActionUp) {
            active_ = false;
            const int64_t dt = (down_ms > 0 && event_ms >= down_ms) ? (event_ms - down_ms) : 0;
            if (dt < kLongPressThresholdMs) {
                cancelled_ = true;
                res.cancelled_current = true;
            }
        }
        return res;
    }

    void reset() {
        active_ = false;
        cancelled_ = true;
        start_x_ = start_y_ = last_x_ = last_y_ = 0.0f;
        path_distance_ = 0.0f;
    }

  private:
    uint64_t next_epoch_ = 0;
    uint64_t epoch_ = 0;
    bool active_ = false;
    bool cancelled_ = true;
    float start_x_ = 0.0f;
    float start_y_ = 0.0f;
    float last_x_ = 0.0f;
    float last_y_ = 0.0f;
    float path_distance_ = 0.0f;
};

// Pure state machine for the Dart UI thread's MenuItemButton press tracking.
// Keeps generation intact across MenuUp -> MenuClick so MenuClick can consume a fired long-press.
class MenuUiHoldState {
  public:
    static constexpr int64_t kLongPressThresholdMs = 400;
    static constexpr int64_t kMaxDurationMs = 15000;

    void begin(const MenuTaskInfo &task, uint64_t generation, uint64_t touch_epoch,
               int64_t now_ms) {
        task_ = task;
        generation_ = generation;
        touch_epoch_ = touch_epoch;
        start_ms_ = now_ms;
        end_ms_ = 0;
        tracking_ = true;
    }

    void finish(int64_t now_ms) {
        if (!tracking_ || end_ms_ != 0) return;
        end_ms_ = now_ms >= start_ms_ ? now_ms : start_ms_;
    }

    void cancel() {
        tracking_ = false;
        generation_ = 0;
        touch_epoch_ = 0;
        start_ms_ = 0;
        end_ms_ = 0;
    }

    bool isTracking() const { return tracking_; }
    uint64_t generation() const { return generation_; }
    uint64_t touchEpoch() const { return touch_epoch_; }
    const MenuTaskInfo &task() const { return task_; }

    int64_t durationMs(int64_t now_ms) const {
        if (!tracking_) return 0;
        const int64_t ref = end_ms_ != 0 ? end_ms_ : now_ms;
        return ref >= start_ms_ ? (ref - start_ms_) : 0;
    }

    // Returns true if MenuClick belongs to the active hold and either already fired at 400ms
    // or reached >= 400ms while enabled (and not cancelled).
    bool matchesClickForConsume(const MenuTaskInfo &clicked_task, uint64_t fired_generation,
                                uint64_t enabled_generation, uint64_t cancelled_touch_epoch,
                                int64_t now_ms, bool &out_needs_fire) const {
        out_needs_fire = false;
        if (!tracking_ || !(clicked_task == task_)) return false;
        if (fired_generation != 0 && fired_generation == generation_) {
            return true;
        }
        if (cancelled_touch_epoch == touch_epoch_) return false;
        if (enabled_generation != generation_) return false;
        const int64_t dur = durationMs(now_ms);
        if (dur >= kLongPressThresholdMs && dur <= kMaxDurationMs) {
            out_needs_fire = true;
            return true;
        }
        return false;
    }

  private:
    MenuTaskInfo task_{};
    uint64_t generation_ = 0;
    uint64_t touch_epoch_ = 0;
    int64_t start_ms_ = 0;
    int64_t end_ms_ = 0;
    bool tracking_ = false;
};

} // namespace unihook::miuihome
