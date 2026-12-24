#include "guest_status.h"

#ifdef USE_ESP32

#include <algorithm>

#include "esphome/core/hal.h"
#include "esphome/core/helpers.h"
#include "esphome/core/log.h"

namespace esphome::guest_status {

static const char *const TAG = "guest_status";

// Always the same, whether or not something has changed.
static constexpr uint32_t INTERVAL_MS = 30;
// Loading a packet only once is not reliable: sometimes it never goes on air.
static constexpr uint32_t RELOAD_MS = 250;
// Old states must not stay on air when Home Assistant is gone. It sends new packets every 20 seconds.
static constexpr uint32_t EXPIRY_MS = 90000;
static constexpr uint32_t CONFIRM_TIMEOUT_MS = 1000;
static constexpr size_t MAX_PACKETS = 8;
// Service data with the UUID 7d3a1004-5b1e-4c7a-9f2d-3e8c61b0a4d1, lowest byte first.
// There is no room for flags; packets that nobody can connect to do not need them.
static constexpr std::array<uint8_t, 18> HEADER{17 + PAYLOAD_SIZE, 0x21, 0xD1, 0xA4, 0xB0, 0x61, 0x8C, 0x3E, 0x2D,
                                                0x9F, 0x7A, 0x4C, 0x1E, 0x5B, 0x04, 0x10, 0x3A, 0x7D};

void GuestStatus::dump_config() {
  ESP_LOGCONFIG(TAG, "Guest status: %u packets, broadcasting: %s", (unsigned) this->packets_.size(),
                YESNO(this->advertising_));
}

void GuestStatus::set_packets_(const std::vector<std::string> &packets) {
  std::vector<Payload> parsed;
  for (const auto &packet : packets) {
    Payload payload;
    if (parsed.size() == MAX_PACKETS || packet.size() != 2 * PAYLOAD_SIZE ||
        parse_hex(packet.c_str(), packet.size(), payload.data(), payload.size()) != 2 * PAYLOAD_SIZE) {
      ESP_LOGE(TAG, "Ignoring packets: need up to %u with %u hex bytes each", (unsigned) MAX_PACKETS,
               (unsigned) PAYLOAD_SIZE);
      return;
    }
    parsed.push_back(payload);
  }
  this->packets_ = std::move(parsed);
  this->updated_at_ = this->loaded_at_ = millis();
  this->index_ = 0;
  this->load_pending_ = true;
}

void GuestStatus::loop() {
  if (!this->ble_->is_active()) {
    this->advertising_ = this->busy_ = false;
    this->load_pending_ = true;
    return;
  }
  const uint32_t now = millis();
  if (this->busy_) {
    if (now - this->requested_at_ < CONFIRM_TIMEOUT_MS)
      return;
    this->busy_ = false;
  }

  if (!this->packets_.empty() && now - this->updated_at_ > EXPIRY_MS) {
    ESP_LOGW(TAG, "No update from Home Assistant, stopping the broadcast");
    this->packets_.clear();
  }
  if (this->packets_.empty()) {
    if (this->advertising_)
      this->stop_();
    return;
  }

  // Several devices take turns.
  if (now - this->loaded_at_ >= (this->packets_.size() > 1 ? INTERVAL_MS : RELOAD_MS)) {
    this->loaded_at_ = now;
    this->index_ = (this->index_ + 1) % this->packets_.size();
    this->load_pending_ = true;
  }
  if (this->load_pending_) {
    this->load_();
  } else if (!this->advertising_) {
    this->start_();
  }
}

void GuestStatus::request_(esp_err_t err, const char *what) {
  // After an error, busy_ delays the next attempt by CONFIRM_TIMEOUT_MS.
  this->busy_ = true;
  this->requested_at_ = millis();
  if (err != ESP_OK)
    ESP_LOGE(TAG, "%s failed: %s", what, esp_err_to_name(err));
}

void GuestStatus::stop_() { this->request_(esp_ble_gap_stop_advertising(), "Stop"); }

void GuestStatus::load_() {
  std::array<uint8_t, HEADER.size() + PAYLOAD_SIZE> data;
  const Payload &payload = this->packets_[this->index_];
  std::copy(payload.begin(), payload.end(), std::copy(HEADER.begin(), HEADER.end(), data.begin()));
  this->load_pending_ = false;
  this->request_(esp_ble_gap_config_adv_data_raw(data.data(), data.size()), "Loading a packet");
}

void GuestStatus::start_() {
  esp_ble_adv_params_t params{};
  params.adv_int_min = params.adv_int_max = INTERVAL_MS * 8 / 5;  // units of 0.625 ms
  params.adv_type = ADV_TYPE_NONCONN_IND;
  params.own_addr_type = BLE_ADDR_TYPE_PUBLIC;
  params.channel_map = ADV_CHNL_ALL;
  params.adv_filter_policy = ADV_FILTER_ALLOW_SCAN_ANY_CON_ANY;
  this->request_(esp_ble_gap_start_advertising(&params), "Start");
}

void GuestStatus::gap_event_handler(esp_gap_ble_cb_event_t event, esp_ble_gap_cb_param_t *param) {
  esp_bt_status_t status;
  switch (event) {
    case ESP_GAP_BLE_ADV_DATA_RAW_SET_COMPLETE_EVT:
      status = param->adv_data_raw_cmpl.status;
      if (status != ESP_BT_STATUS_SUCCESS)
        this->load_pending_ = true;
      break;
    case ESP_GAP_BLE_ADV_START_COMPLETE_EVT:
      status = param->adv_start_cmpl.status;
      this->advertising_ = status == ESP_BT_STATUS_SUCCESS;
      break;
    case ESP_GAP_BLE_ADV_STOP_COMPLETE_EVT:
      status = param->adv_stop_cmpl.status;
      this->advertising_ = false;
      break;
    default:
      return;
  }
  if (status != ESP_BT_STATUS_SUCCESS) {
    // Stay busy, so that the next attempt waits.
    ESP_LOGE(TAG, "Bluetooth event %d reports status %d", event, status);
    return;
  }
  this->busy_ = false;
}

}  // namespace esphome::guest_status

#endif  // USE_ESP32
