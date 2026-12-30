# Printing straight to a chosen printer

A web page in Chrome or Edge cannot see the computer's printers. A small program, QZ Tray (https://qz.io),
runs on the school's computer and does it. Without the steps in part 1 everything works, but QZ Tray asks
"Allow" every time something is printed.

## 1. Once, on the server

Create one certificate for SoftSchool, in a folder OUTSIDE the project (both repositories are public):

    sudo mkdir -p /etc/softschool/printing && cd /etc/softschool/printing
    sudo openssl req -x509 -newkey rsa:2048 -sha512 -days 3650 -nodes \
      -keyout private-key.pem -out certificate.pem -subj "/C=PK/O=SoftSchool/CN=thesoftschool.com"

Let only the account that runs the backend read `private-key.pem`. Then add to the server's `.env`:

    PRINTING_CERTIFICATE_FILE=/etc/softschool/printing/certificate.pem
    PRINTING_PRIVATE_KEY_FILE=/etc/softschool/printing/private-key.pem

Restart the backend. If the log says "Printing certificate not used", it also says why.

Keep a copy of both files. Never commit or send `private-key.pem`. If it is lost or leaked, create a new pair
and repeat step 3 below on every computer.

## 2. On each school computer: install QZ Tray

Download it from https://qz.io/download, install it and leave it running (it starts with Windows).

## 3. On each school computer: trust SoftSchool

1. SoftSchool > Settings > Fees & Finance > Receipt Printing: turn on "Use multiple printers", press Find Printers.
2. Press "Download certificate".
3. Right-click the QZ Tray icon beside the clock > Advanced > Site Manager, and drag the downloaded file into it.
4. Restart QZ Tray and press Find Printers again. If a box still asks, tick "Remember this decision" and press Allow.

## 4. Choose the printers

Turn on "Use multiple printers" first (Receipt Printing or Voucher Management). While it is off, every print opens
the browser's normal print window and QZ Tray is not used.

Choose a printer for vouchers, fee receipts and salary slips. The choice is kept on that computer only.
