#ifndef BTYPORT_TEST_PROTOCOL_FIXTURES_H
#define BTYPORT_TEST_PROTOCOL_FIXTURES_H

#include <fstream>
#include <map>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>
#include <utility>
#include <cstdint>

// TSV/hex loader only; all framing and session decisions use production code.
inline std::vector<std::vector<std::string>> sharedProtocolRows(const std::string& file) {
  std::ifstream input(std::string(BTYPORT_PROTOCOL_FIXTURE_DIR) + "/" + file);
  if (!input) throw std::runtime_error("Shared protocol fixture not found");
  std::vector<std::vector<std::string>> rows;
  std::string line;
  while (std::getline(input, line)) {
    if (!line.empty() && line.back() == '\r') line.pop_back();
    if (line.empty() || line[0] == '#') continue;
    std::istringstream row(line);
    std::vector<std::string> fields;
    std::string field;
    while (std::getline(row, field, '\t')) fields.push_back(field);
    rows.push_back(std::move(fields));
  }
  return rows;
}

inline std::vector<uint8_t> fixtureHex(const std::string& hex) {
  if (hex == "-") return {};
  if (hex.size() % 2) throw std::runtime_error("Odd fixture hex length");
  std::vector<uint8_t> bytes;
  for (size_t offset = 0; offset < hex.size(); offset += 2) {
    size_t consumed = 0;
    auto byte = std::stoul(hex.substr(offset, 2), &consumed, 16);
    if (consumed != 2 || byte > 255) throw std::runtime_error("Invalid fixture byte");
    bytes.push_back(static_cast<uint8_t>(byte));
  }
  return bytes;
}

inline std::vector<std::string> fixtureNames(const std::string& names) {
  if (names == "-") return {};
  std::istringstream input(names);
  std::vector<std::string> result;
  std::string name;
  while (std::getline(input, name, ',')) result.push_back(name);
  return result;
}

inline std::map<std::string, std::vector<uint8_t>> sharedProtocolFrames() {
  std::map<std::string, std::vector<uint8_t>> frames;
  for (const auto& fields : sharedProtocolRows("frames.tsv")) {
    if (fields.size() != 5 || !frames.emplace(fields[0], fixtureHex(fields[4])).second)
      throw std::runtime_error("Invalid or duplicate shared frame fixture row");
  }
  return frames;
}

#endif
