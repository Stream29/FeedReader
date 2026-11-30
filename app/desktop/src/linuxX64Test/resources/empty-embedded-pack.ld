SECTIONS {
  .rodata.feed_test_pack : {
    kauri_assets_start = .;
    BYTE(0x4b) BYTE(0x41) BYTE(0x55) BYTE(0x52)
    LONG(0)
    kauri_assets_end = .;
  }
} INSERT AFTER .rodata;
