#include "win_receiver.h"

#include <setupapi.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wctype.h>

static bool is_libusb_compatible_service(const wchar_t *svc) {
    if (!svc || !svc[0]) return false;
    return _wcsicmp(svc, L"WinUSB") == 0 ||
           _wcsicmp(svc, L"libusbK") == 0 ||
           _wcsicmp(svc, L"libusb0") == 0;
}

static bool parse_hex4_after(const wchar_t *str, const wchar_t *tag, uint16_t *out_val) {
    size_t tag_len = wcslen(tag);
    for (const wchar_t *p = str; *p; p++) {
        if (_wcsnicmp(p, tag, tag_len) == 0) {
            const wchar_t *hex = p + tag_len;
            uint16_t v = 0;
            for (int i = 0; i < 4; i++) {
                wchar_t c = hex[i];
                uint16_t d;
                if (c >= L'0' && c <= L'9') d = (uint16_t)(c - L'0');
                else if (c >= L'a' && c <= L'f') d = (uint16_t)(c - L'a' + 10);
                else if (c >= L'A' && c <= L'F') d = (uint16_t)(c - L'A' + 10);
                else return false;
                v = (uint16_t)((v << 4) | d);
            }
            *out_val = v;
            return true;
        }
    }
    return false;
}

static bool contains_icase_w(const wchar_t *haystack, const wchar_t *needle) {
    size_t nlen = wcslen(needle);
    if (nlen == 0) return true;
    for (const wchar_t *p = haystack; *p; p++) {
        if (_wcsnicmp(p, needle, nlen) == 0) return true;
    }
    return false;
}

static void format_friendly_driver_w(const wchar_t *svc, wchar_t *out, size_t cap) {
    if (!svc || !svc[0]) {
        wcsncpy(out, L"(Nenhum driver instalado)", cap - 1);
    } else if (_wcsicmp(svc, L"WUDFRd") == 0) {
        wcsncpy(out, L"WUDFRd (MTP Samsung)", cap - 1);
    } else if (_wcsicmp(svc, L"usbccgp") == 0) {
        wcsncpy(out, L"usbccgp (USB Composite)", cap - 1);
    } else if (_wcsicmp(svc, L"ssudmdm") == 0 || _wcsicmp(svc, L"dg_ssudbus") == 0 || _wcsicmp(svc, L"ssudbus") == 0) {
        swprintf(out, cap, L"%ls (Samsung USB)", svc);
    } else {
        wcsncpy(out, svc, cap - 1);
    }
    out[cap - 1] = L'\0';
}

/*
 * Inspects live Windows USB device tree via SetupAPI (Win7 SP1+ built-in) to detect
 * Samsung (04E8) and Android AOA (18D1:2D00/2D01) devices and verify whether WinUSB
 * (or libusbK / libusb0) is bound via Zadig.
 */
void win_usb_diagnose_driver(exd_win_usb_diag_t *out_diag) {
    if (!out_diag) return;
    memset(out_diag, 0, sizeof(*out_diag));
    out_diag->state = WIN_USB_DIAG_NONE;

    HDEVINFO devs = SetupDiGetClassDevsW(NULL, L"USB", NULL, DIGCF_ALLCLASSES | DIGCF_PRESENT);
    if (devs == INVALID_HANDLE_VALUE) {
        return;
    }

    bool found_aoa = false;
    bool aoa_has_winusb = false;
    exd_win_usb_diag_t aoa_bad;
    memset(&aoa_bad, 0, sizeof(aoa_bad));

    bool found_samsung = false;
    bool samsung_has_winusb = false;
    exd_win_usb_diag_t sam_bad;
    memset(&sam_bad, 0, sizeof(sam_bad));

    SP_DEVINFO_DATA dev_data;
    dev_data.cbSize = sizeof(dev_data);

    for (DWORD idx = 0; SetupDiEnumDeviceInfo(devs, idx, &dev_data); idx++) {
        wchar_t hwid[512];
        memset(hwid, 0, sizeof(hwid));
        if (!SetupDiGetDeviceRegistryPropertyW(devs, &dev_data, SPDRP_HARDWAREID,
                                               NULL, (PBYTE)hwid, sizeof(hwid) - sizeof(wchar_t), NULL)) {
            continue;
        }

        uint16_t vid = 0, pid = 0;
        if (!parse_hex4_after(hwid, L"VID_", &vid) || !parse_hex4_after(hwid, L"PID_", &pid)) {
            continue;
        }

        bool is_aoa = (vid == EXD_USB_VID_GOOGLE && (pid == EXD_USB_PID_AOA || pid == EXD_USB_PID_AOA_ADB));
        bool is_sam = (vid == EXD_USB_VID_SAMSUNG);
        if (!is_aoa && !is_sam) continue;

        wchar_t svc[128];
        memset(svc, 0, sizeof(svc));
        SetupDiGetDeviceRegistryPropertyW(devs, &dev_data, SPDRP_SERVICE,
                                          NULL, (PBYTE)svc, sizeof(svc) - sizeof(wchar_t), NULL);

        wchar_t desc[128];
        memset(desc, 0, sizeof(desc));
        if (!SetupDiGetDeviceRegistryPropertyW(devs, &dev_data, SPDRP_FRIENDLYNAME,
                                               NULL, (PBYTE)desc, sizeof(desc) - sizeof(wchar_t), NULL) ||
            !desc[0]) {
            SetupDiGetDeviceRegistryPropertyW(devs, &dev_data, SPDRP_DEVICEDESC,
                                              NULL, (PBYTE)desc, sizeof(desc) - sizeof(wchar_t), NULL);
        }
        if (!desc[0]) {
            swprintf(desc, 128, is_aoa ? L"Android Accessory Interface" : L"Samsung Galaxy USB Device");
        }

        bool good = is_libusb_compatible_service(svc);
        bool has_mi = contains_icase_w(hwid, L"&MI_");
        bool is_mi00 = contains_icase_w(hwid, L"&MI_00");

        if (is_aoa) {
            found_aoa = true;
            /* For 2D00 (single iface) or 2D01 MI_00 (Accessory iface), WinUSB/libusbK must be bound */
            if (good && (!has_mi || is_mi00)) {
                aoa_has_winusb = true;
            } else if (!aoa_bad.vid || is_mi00 || !has_mi) {
                aoa_bad.state = WIN_USB_DIAG_AOA_BAD_DRIVER;
                aoa_bad.vid = vid;
                aoa_bad.pid = pid;
                wcsncpy(aoa_bad.device_name, desc, 127);
                format_friendly_driver_w(svc, aoa_bad.driver_name, 64);
                wcsncpy(aoa_bad.hw_id, hwid, 159);
            }
        } else if (is_sam) {
            found_samsung = true;
            if (good) {
                samsung_has_winusb = true;
            } else if (!sam_bad.vid || !has_mi) {
                /* Prefer reporting the main composite/parent Samsung entry so Zadig instructions match */
                sam_bad.state = WIN_USB_DIAG_SAMSUNG_BAD_DRIVER;
                sam_bad.vid = vid;
                sam_bad.pid = pid;
                wcsncpy(sam_bad.device_name, desc, 127);
                format_friendly_driver_w(svc, sam_bad.driver_name, 64);
                wcsncpy(sam_bad.hw_id, hwid, 159);
            }
        }
    }

    SetupDiDestroyDeviceInfoList(devs);

    if (found_aoa) {
        if (aoa_has_winusb) {
            out_diag->state = WIN_USB_DIAG_READY;
            out_diag->vid = EXD_USB_VID_GOOGLE;
            out_diag->pid = EXD_USB_PID_AOA;
            wcsncpy(out_diag->device_name, L"Android Accessory Interface", 127);
            wcsncpy(out_diag->driver_name, L"WinUSB", 63);
        } else {
            *out_diag = aoa_bad;
        }
    } else if (found_samsung) {
        if (samsung_has_winusb) {
            out_diag->state = WIN_USB_DIAG_READY;
            out_diag->vid = EXD_USB_VID_SAMSUNG;
            wcsncpy(out_diag->device_name, L"Samsung Galaxy (WinUSB OK)", 127);
            wcsncpy(out_diag->driver_name, L"WinUSB", 63);
        } else {
            *out_diag = sam_bad;
        }
    }
}

/*
 * Identical 13-byte Android Generic.kl HID Gamepad Report Descriptor as Linux receiver
 */
static const uint8_t kGamepadHidReportDesc[] = {
    0x05, 0x01, 0x09, 0x05, 0xA1, 0x01, 0xA1, 0x00,
    /* 16 Buttons -> 2 bytes */
    0x05, 0x09, 0x19, 0x01, 0x29, 0x10, 0x15, 0x00, 0x25, 0x01,
    0x75, 0x01, 0x95, 0x10, 0x81, 0x02,
    /* Hat Switch (4b) + pad (4b) -> 1 byte */
    0x05, 0x01, 0x09, 0x39, 0x15, 0x00, 0x25, 0x07, 0x35, 0x00,
    0x46, 0x3B, 0x01, 0x65, 0x14, 0x75, 0x04, 0x95, 0x01, 0x81, 0x42,
    0x65, 0x00, 0x75, 0x04, 0x95, 0x01, 0x81, 0x03,
    /* Dual Analog Sticks X, Y, Z, Rz -> 8 bytes */
    0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x32, 0x09, 0x35,
    0x16, 0x00, 0x80, 0x26, 0xFF, 0x7F, 0x75, 0x10, 0x95, 0x04, 0x81, 0x02,
    /* Simulation Triggers: Brake (LT) & Accelerator (RT) -> 2 bytes */
    0x05, 0x02, 0x09, 0xC5, 0x09, 0xC4, 0x15, 0x00, 0x26, 0xFF, 0x00,
    0x75, 0x08, 0x95, 0x02, 0x81, 0x02,
    0xC0, 0xC0
};

static int aoa_send_string(libusb_device_handle *handle, uint16_t index, const char *str) {
    size_t len = strlen(str) + 1;
    return libusb_control_transfer(
        handle,
        LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
        AOA_REQ_SEND_STRING,
        0, index,
        (unsigned char *)str, (uint16_t)len,
        1500
    );
}

static bool is_aoa_pid(uint16_t pid) {
    return pid == EXD_USB_PID_AOA || pid == EXD_USB_PID_AOA_ADB;
}

static int claim_aoa_device(libusb_context *ctx,
                            libusb_device *usb_dev,
                            const struct libusb_device_descriptor *desc,
                            bool verbose,
                            exd_aoa_device_t *out) {
    libusb_device_handle *handle = NULL;
    int rc = libusb_open(usb_dev, &handle);
    if (rc != 0) {
        if (verbose || rc == LIBUSB_ERROR_NOT_SUPPORTED) {
            fprintf(stderr,
                    "[AOA] libusb_open(0x%04x:0x%04x) failed: %s\n"
                    "      On Windows, bind WinUSB driver to Android Accessory Interface using Zadig.\n",
                    desc->idVendor, desc->idProduct, libusb_error_name(rc));
        }
        return rc;
    }

    struct libusb_config_descriptor *cfg = NULL;
    rc = libusb_get_active_config_descriptor(usb_dev, &cfg);
    if (rc != 0) {
        libusb_close(handle);
        return rc;
    }

    int found_iface = -1;
    uint8_t ep_in = 0, ep_out = 0;
    uint16_t max_in = 512, max_out = 512;

    for (uint8_t i = 0; i < cfg->bNumInterfaces; i++) {
        const struct libusb_interface *iface = &cfg->interface[i];
        if (iface->num_altsetting <= 0) continue;
        const struct libusb_interface_descriptor *alt = &iface->altsetting[0];
        if (alt->bInterfaceClass != LIBUSB_CLASS_VENDOR_SPEC || alt->bInterfaceSubClass != 0xFF) {
            continue;
        }
        uint8_t cand_in = 0, cand_out = 0;
        uint16_t cand_max_in = 512, cand_max_out = 512;
        for (uint8_t e = 0; e < alt->bNumEndpoints; e++) {
            const struct libusb_endpoint_descriptor *ep = &alt->endpoint[e];
            if ((ep->bmAttributes & LIBUSB_TRANSFER_TYPE_MASK) != LIBUSB_TRANSFER_TYPE_BULK) continue;
            if ((ep->bEndpointAddress & LIBUSB_ENDPOINT_DIR_MASK) == LIBUSB_ENDPOINT_IN) {
                if (cand_in == 0) { cand_in = ep->bEndpointAddress; cand_max_in = ep->wMaxPacketSize; }
            } else {
                if (cand_out == 0) { cand_out = ep->bEndpointAddress; cand_max_out = ep->wMaxPacketSize; }
            }
        }
        if (cand_in && cand_out) {
            found_iface = alt->bInterfaceNumber;
            ep_in = cand_in;
            ep_out = cand_out;
            max_in = cand_max_in;
            max_out = cand_max_out;
            break;
        }
    }
    libusb_free_config_descriptor(cfg);

    if (found_iface < 0) {
        libusb_close(handle);
        return LIBUSB_ERROR_NOT_FOUND;
    }

    rc = libusb_claim_interface(handle, found_iface);
    if (rc != 0) {
        if (verbose) {
            fprintf(stderr, "[AOA] claim_interface(%d) failed: %s\n",
                    found_iface, libusb_error_name(rc));
        }
        libusb_close(handle);
        return rc;
    }

    libusb_clear_halt(handle, ep_in);
    libusb_clear_halt(handle, ep_out);

    memset(out, 0, sizeof(*out));
    out->usb_ctx = ctx;
    out->dev_handle = handle;
    out->interface_num = found_iface;
    out->ep_in = ep_in;
    out->ep_out = ep_out;
    out->max_packet_in = max_in;
    out->max_packet_out = max_out;
    out->vid = desc->idVendor;
    out->pid = desc->idProduct;

    if (verbose) {
        fprintf(stderr, "[AOA] Claimed 0x%04x:0x%04x iface=%d EP_IN=0x%02x EP_OUT=0x%02x\n",
                out->vid, out->pid, out->interface_num, out->ep_in, out->ep_out);
    }
    return 0;
}

static int find_and_claim_existing_aoa(libusb_context *ctx, bool verbose, exd_aoa_device_t *out) {
    libusb_device **list = NULL;
    ssize_t cnt = libusb_get_device_list(ctx, &list);
    if (cnt < 0) return (int)cnt;

    int rc = LIBUSB_ERROR_NO_DEVICE;
    for (ssize_t i = 0; i < cnt; i++) {
        struct libusb_device_descriptor desc;
        if (libusb_get_device_descriptor(list[i], &desc) != 0) continue;
        if (desc.idVendor == EXD_USB_VID_GOOGLE && is_aoa_pid(desc.idProduct)) {
            rc = claim_aoa_device(ctx, list[i], &desc, verbose, out);
            if (rc == 0) break;
        }
    }
    libusb_free_device_list(list, 1);
    return rc;
}

static int switch_samsung_to_aoa(libusb_context *ctx, const char *description, bool verbose) {
    libusb_device **list = NULL;
    ssize_t cnt = libusb_get_device_list(ctx, &list);
    if (cnt < 0) return (int)cnt;

    int switched = LIBUSB_ERROR_NO_DEVICE;
    for (ssize_t i = 0; i < cnt; i++) {
        struct libusb_device_descriptor desc;
        if (libusb_get_device_descriptor(list[i], &desc) != 0) continue;
        if (desc.idVendor != EXD_USB_VID_SAMSUNG) continue;

        libusb_device_handle *handle = NULL;
        int rc = libusb_open(list[i], &handle);
        if (rc != 0) {
            if (verbose) {
                fprintf(stderr, "[AOA] Found Samsung 0x%04x:0x%04x but libusb_open failed: %s\n",
                        desc.idVendor, desc.idProduct, libusb_error_name(rc));
            }
            switched = rc;
            continue;
        }

        uint8_t proto_buf[2] = {0, 0};
        rc = libusb_control_transfer(
            handle,
            LIBUSB_ENDPOINT_IN | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
            AOA_REQ_GET_PROTOCOL,
            0, 0, proto_buf, sizeof(proto_buf), 1500
        );
        if (rc < 2) {
            libusb_close(handle);
            continue;
        }

        const char *desc_str = (description && description[0]) ? description : AOA_STR_DESC_MIRROR;
        rc = aoa_send_string(handle, AOA_STR_IDX_MANUFACTURER, AOA_STR_MANUFACTURER);
        if (rc >= 0) rc = aoa_send_string(handle, AOA_STR_IDX_MODEL, AOA_STR_MODEL);
        if (rc >= 0) rc = aoa_send_string(handle, AOA_STR_IDX_DESCRIPTION, desc_str);
        if (rc >= 0) rc = aoa_send_string(handle, AOA_STR_IDX_VERSION, AOA_STR_VERSION);
        if (rc >= 0) rc = aoa_send_string(handle, AOA_STR_IDX_URI, AOA_STR_URI);
        if (rc >= 0) rc = aoa_send_string(handle, AOA_STR_IDX_SERIAL, AOA_STR_SERIAL);

        if (rc >= 0) {
            rc = libusb_control_transfer(
                handle,
                LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
                AOA_REQ_START_ACCESSORY,
                0, 0, NULL, 0, 1500
            );
        }
        libusb_close(handle);

        if (rc >= 0) {
            switched = 0;
            break;
        }
        switched = rc;
    }

    libusb_free_device_list(list, 1);
    return switched;
}

int aoa_open_or_switch(libusb_context *ctx,
                       const char *description,
                       bool verbose,
                       exd_aoa_device_t *out_dev) {
    int rc = find_and_claim_existing_aoa(ctx, verbose, out_dev);
    if (rc == 0) return 0;
    /* Preserve WinUSB driver errors if phone is ALREADY in AOA mode without WinUSB bound! */
    if (rc == LIBUSB_ERROR_NOT_SUPPORTED || rc == LIBUSB_ERROR_ACCESS) {
        return rc;
    }

    rc = switch_samsung_to_aoa(ctx, description, verbose);
    if (rc != 0) return rc;

    int last_aoa_err = LIBUSB_ERROR_TIMEOUT;
    for (int attempt = 0; attempt < 60; attempt++) {
        Sleep(100);
        rc = find_and_claim_existing_aoa(ctx, verbose, out_dev);
        if (rc == 0) {
            Sleep(150);
            return 0;
        }
        if (rc == LIBUSB_ERROR_NOT_SUPPORTED || rc == LIBUSB_ERROR_ACCESS) {
            last_aoa_err = rc;
            /* After 1.5s of steady NOT_SUPPORTED, Windows has finished enumerating AOA without WinUSB */
            if (attempt >= 15) {
                return rc;
            }
        }
    }
    return last_aoa_err;
}

void aoa_close(exd_aoa_device_t *dev) {
    if (!dev || !dev->dev_handle) return;
    if (dev->gamepad_hid_registered) {
        aoa_hid_unregister_gamepad(dev);
    }
    libusb_release_interface(dev->dev_handle, dev->interface_num);
    libusb_close(dev->dev_handle);
    dev->dev_handle = NULL;
}

int aoa_hid_register_gamepad(exd_aoa_device_t *dev, uint16_t hid_id) {
    if (!dev || !dev->dev_handle) return LIBUSB_ERROR_INVALID_PARAM;
    if (dev->gamepad_hid_registered && dev->gamepad_hid_id == hid_id) return 0;

    const uint16_t desc_len = (uint16_t)sizeof(kGamepadHidReportDesc);
    libusb_control_transfer(
        dev->dev_handle,
        LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
        AOA_REQ_UNREGISTER_HID, hid_id, 0, NULL, 0, 500
    );

    int rc = libusb_control_transfer(
        dev->dev_handle,
        LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
        AOA_REQ_REGISTER_HID, hid_id, desc_len, NULL, 0, 1000
    );
    if (rc < 0) return rc;

    uint16_t offset = 0;
    while (offset < desc_len) {
        uint16_t chunk = (desc_len - offset > 64) ? 64 : (uint16_t)(desc_len - offset);
        rc = libusb_control_transfer(
            dev->dev_handle,
            LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
            AOA_REQ_SET_HID_REPORT_DESC,
            hid_id, offset,
            (unsigned char *)(kGamepadHidReportDesc + offset), chunk, 1000
        );
        if (rc < 0) return rc;
        offset = (uint16_t)(offset + chunk);
    }

    dev->gamepad_hid_registered = true;
    dev->gamepad_hid_id = hid_id;
    return 0;
}

static void LIBUSB_CALL aoa_hid_async_cb(struct libusb_transfer *xfer) {
    free(xfer->buffer);
    libusb_free_transfer(xfer);
}

int aoa_hid_send_gamepad_report(exd_aoa_device_t *dev,
                                const exd_aoa_gamepad_report_t *report) {
    if (!dev || !dev->dev_handle || !dev->gamepad_hid_registered || !report) {
        return LIBUSB_ERROR_INVALID_PARAM;
    }
    size_t buf_len = LIBUSB_CONTROL_SETUP_SIZE + sizeof(*report);
    uint8_t *buf = (uint8_t *)malloc(buf_len);
    if (!buf) return LIBUSB_ERROR_NO_MEM;
    struct libusb_transfer *xfer = libusb_alloc_transfer(0);
    if (!xfer) { free(buf); return LIBUSB_ERROR_NO_MEM; }

    libusb_fill_control_setup(
        buf,
        LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
        AOA_REQ_SEND_HID_EVENT,
        dev->gamepad_hid_id, 0, (uint16_t)sizeof(*report)
    );
    memcpy(buf + LIBUSB_CONTROL_SETUP_SIZE, report, sizeof(*report));
    libusb_fill_control_transfer(xfer, dev->dev_handle, buf, aoa_hid_async_cb, NULL, 200);

    int rc = libusb_submit_transfer(xfer);
    if (rc != 0) {
        free(buf);
        libusb_free_transfer(xfer);
    }
    return rc;
}

void aoa_hid_unregister_gamepad(exd_aoa_device_t *dev) {
    if (!dev || !dev->dev_handle || !dev->gamepad_hid_registered) return;
    libusb_control_transfer(
        dev->dev_handle,
        LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
        AOA_REQ_UNREGISTER_HID, dev->gamepad_hid_id, 0, NULL, 0, 300
    );
    dev->gamepad_hid_registered = false;
}
