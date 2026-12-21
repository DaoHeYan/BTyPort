#ifndef SRC_SPPREPLYQUEUE_H_
#define SRC_SPPREPLYQUEUE_H_

#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <utility>
#include <vector>

namespace BTyPort {

// No event-loop or syscall dependency: short writes keep their offset and enqueue deadline.
class SppReplyQueue {
 public:
  static constexpr size_t MaxBytes = 64 * 1024;
  static constexpr uint64_t DeadlineUsec = 1000000;
  static constexpr size_t MaxWritesPerCallback = 64;
  struct WriteResult {
    std::ptrdiff_t count;
    int error = 0;
  };
  enum class FlushResult { Drained, Pending, Expired, Failed };

  bool append(std::vector<uint8_t> bytes, uint64_t now) {
    if (bytes.empty() || bytes.size() > MaxBytes - pendingBytes_) return false;
    pendingBytes_ += bytes.size();
    frames_.push_back({std::move(bytes), 0, now + DeadlineUsec});
    return true;
  }

  bool empty() const { return frames_.empty(); }
  size_t pendingBytes() const { return pendingBytes_; }
  uint64_t deadline() const { return empty() ? 0 : frames_.front().deadline; }

  template <typename Write, typename Now>
  FlushResult flush(Write write, Now now) {
    // Bound syscall work as well as memory. EINTR / EAGAIN yield rather than spin.
    for (size_t attempt = 0; attempt < MaxWritesPerCallback; ++attempt) {
      if (empty()) return FlushResult::Drained;
      auto& frame = frames_.front();
      if (now() >= frame.deadline) return FlushResult::Expired;
      const auto remaining = frame.bytes.size() - frame.offset;
      auto result = write(frame.bytes.data() + frame.offset, remaining);
      if (result.count < 0 &&
          (result.error == EINTR || result.error == EAGAIN || result.error == EWOULDBLOCK))
        return FlushResult::Pending;
      if (result.count <= 0 || static_cast<size_t>(result.count) > remaining)
        return FlushResult::Failed;
      frame.offset += static_cast<size_t>(result.count);
      pendingBytes_ -= static_cast<size_t>(result.count);
      if (frame.offset == frame.bytes.size()) frames_.pop_front();
    }
    return empty() ? FlushResult::Drained : FlushResult::Pending;
  }

 private:
  struct Frame {
    std::vector<uint8_t> bytes;
    size_t offset;
    uint64_t deadline;
  };
  size_t pendingBytes_ = 0;
  std::deque<Frame> frames_;
};

}  // namespace BTyPort
#endif  // SRC_SPPREPLYQUEUE_H_
