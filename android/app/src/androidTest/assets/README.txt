OrderFlow test fixture: test-user-001-qr.png

A 512 x 512 black/white QR code encoding exactly TEST-USER-001, with a
four-module quiet zone. Generated from that literal string using ZXing
QRCodeWriter 3.5.4. It contains only the explicitly reserved test credential,
not production employee data. Used by OfflineBarcodeTest to exercise the
bundled ML Kit recognizer without a network permission or camera mock.

The 512 x 160 Code 128 and Code 39 fixtures encode EMP-C128 and EMP-C39,
respectively. Both were generated with ZXing 3.5.4 from those literal values.
