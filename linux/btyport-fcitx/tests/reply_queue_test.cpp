#include "SppReplyQueue.h"
#include "ProtocolFixtures.h"

#include <deque>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

using BTyPort::SppReplyQueue;
using Result = SppReplyQueue::FlushResult;
using WriteResult = SppReplyQueue::WriteResult;

void check(bool value, const char* message) {
  if (!value) throw std::runtime_error(message);
}

struct Writer {
  Writer() = default;
  explicit Writer(std::deque<WriteResult> initial) : script(std::move(initial)) {}
  std::deque<WriteResult> script;
  std::vector<uint8_t> output;
  size_t calls = 0;
  WriteResult operator()(const uint8_t* data, size_t remaining) {
    ++calls;
    auto result = script.empty() ? WriteResult{static_cast<std::ptrdiff_t>(remaining), 0} : script.front();
    if (!script.empty()) script.pop_front();
    if (result.count > 0 && static_cast<size_t>(result.count) <= remaining)
      output.insert(output.end(), data, data + result.count);
    return result;
  }
};

Result flush(SppReplyQueue& queue, Writer& writer, uint64_t& now) {
  return queue.flush([&](const uint8_t* p, size_t n) { return writer(p, n); }, [&] { return now; });
}

void frameFaults(const std::vector<uint8_t>& frame) {
  uint64_t now = 100;
  SppReplyQueue queue;
  Writer writer{{{-1, EAGAIN}}};
  check(queue.append(frame, now), "append failed");
  check(flush(queue, writer, now) == Result::Pending && writer.calls == 1, "EAGAIN did not yield");
  const auto deadline = queue.deadline();
  now += 500000;
  writer.script = {{2, 0}, {-1, EAGAIN}};
  check(flush(queue, writer, now) == Result::Pending, "partial/EAGAIN did not remain pending");
  check(queue.pendingBytes() == frame.size() - 2 && queue.deadline() == deadline, "offset/deadline lost");
  check(flush(queue, writer, now) == Result::Drained && writer.output == frame, "partial retry corrupted frame");
  check(queue.empty() && queue.pendingBytes() == 0, "completed frame remains queued");

  SppReplyQueue expired;
  check(expired.append(frame, now), "expiry append failed");
  writer = Writer{{{2, 0}, {-1, EAGAIN}}};
  check(flush(expired, writer, now) == Result::Pending, "expiry setup failed");
  now = expired.deadline();
  const auto calls = writer.calls;
  check(flush(expired, writer, now) == Result::Expired && writer.calls == calls, "deadline retried or was extended");

  for (int error : {EPIPE, EIO}) {
    SppReplyQueue failed;
    check(failed.append(frame, now), "failure append failed");
    writer = Writer{{{2, 0}, {-1, error}}};
    check(flush(failed, writer, now) == Result::Failed, "fatal error was ignored");
    check(writer.output == std::vector<uint8_t>(frame.begin(), frame.begin() + 2), "fatal write skipped bytes");
  }
  SppReplyQueue zero;
  check(zero.append(frame, now), "zero append failed");
  writer = Writer{{{0, 0}}};
  check(flush(zero, writer, now) == Result::Failed, "zero write was ignored");

  SppReplyQueue interrupted;
  check(interrupted.append(frame, now), "EINTR append failed");
  writer = Writer{{{-1, EINTR}}};
  check(flush(interrupted, writer, now) == Result::Pending && writer.calls == 1, "EINTR busy retry");
  check(flush(interrupted, writer, now) == Result::Drained && writer.output == frame, "EINTR lost frame");
}

int main() {
  try {
    // Shared WELCOME/PONG/TEXT_RESULT wire bytes, also consumed by Android/Helper/IBus.
    const auto shared = sharedProtocolFrames();
    const std::vector<std::vector<uint8_t>> frames{
        shared.at("welcome_linux"), shared.at("pong"), shared.at("result_success")};
    for (const auto& frame : frames) frameFaults(frame);

    uint64_t now = 10;
    SppReplyQueue ordered;
    Writer writer;
    std::vector<uint8_t> expected;
    for (const auto& frame : frames) {
      check(ordered.append(frame, now++), "FIFO append failed");
      writer.script = {{-1, EAGAIN}};
      check(flush(ordered, writer, now) == Result::Pending, "FIFO EAGAIN failed");
      expected.insert(expected.end(), frame.begin(), frame.end());
    }
    check(flush(ordered, writer, now) == Result::Drained && writer.output == expected, "reply overtook partial frame");

    SppReplyQueue bounded;
    check(bounded.append(std::vector<uint8_t>(SppReplyQueue::MaxBytes, 1), now), "bound setup failed");
    check(!bounded.append({2}, now), "queue limit not enforced");
    check(bounded.pendingBytes() == SppReplyQueue::MaxBytes, "overflow mutated queue");

    SppReplyQueue budget;
    check(budget.append(std::vector<uint8_t>(SppReplyQueue::MaxWritesPerCallback + 10, 1), now), "budget setup failed");
    size_t calls = 0;
    auto oneByte = [&](const uint8_t*, size_t) { ++calls; return WriteResult{1, 0}; };
    check(budget.flush(oneByte, [&] { return now; }) == Result::Pending, "budget did not yield");
    check(calls == SppReplyQueue::MaxWritesPerCallback && budget.pendingBytes() == 10, "syscall budget not enforced");
    check(budget.flush(oneByte, [&] { return now; }) == Result::Drained, "budget lost remainder");
    std::cout << "Reply queue fault tests passed for WELCOME, PONG and TEXT_RESULT\n";
    return 0;
  } catch (const std::exception& ex) {
    std::cerr << ex.what() << '\n';
    return 1;
  }
}
