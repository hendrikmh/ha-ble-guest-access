#pragma once

#ifdef USE_ESP32

#include <esp_gap_ble_api.h>

#include <array>
#include <string>
#include <vector>

#include "esphome/components/esp32_ble/ble.h"
#include "esphome/core/component.h"

namespace esphome::guest_status {

/// Bytes left for us in a 31 byte advertisement after the header and the UUID.
static constexpr size_t PAYLOAD_SIZE = 13;

/// Sends packets made by Home Assistant as non-connectable broadcasts, one device's packet at a time.
/// The proxy cannot read the packets: it never gets a key.
class GuestStatus : public Component {
 public:
  void set_ble(esp32_ble::ESP32BLE *ble) { this->ble_ = ble; }

  void loop() override;
  void dump_config() override;
  float get_setup_priority() const override { return setup_priority::AFTER_BLUETOOTH; }

  /// Replace all packets (hex, PAYLOAD_SIZE bytes each). No packets stops the broadcast.
  template<typename Strings> void set_packets(const Strings &packets) {
    std::vector<std::string> list;
    for (const auto &packet : packets)
      list.emplace_back(packet.c_str(), packet.size());
    this->set_packets_(list);
  }

  void gap_event_handler(esp_gap_ble_cb_event_t event, esp_ble_gap_cb_param_t *param);

 protected:
  using Payload = std::array<uint8_t, PAYLOAD_SIZE>;

  void set_packets_(const std::vector<std::string> &packets);
  void request_(esp_err_t err, const char *what);
  void stop_();
  void load_();
  void start_();

  esp32_ble::ESP32BLE *ble_{nullptr};
  std::vector<Payload> packets_;
  size_t index_{0};
  uint32_t updated_at_{0};
  uint32_t loaded_at_{0};
  uint32_t requested_at_{0};
  bool load_pending_{false};
  bool advertising_{false};
  bool busy_{false};  // waiting for the Bluetooth stack to confirm the last request
};

}  // namespace esphome::guest_status

#endif  // USE_ESP32
