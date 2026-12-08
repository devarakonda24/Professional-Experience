# WhatsApp Relay for ExecuTorch Llama Food Assessment

A FastAPI-based webhook relay that connects WhatsApp Cloud API to the on-device Android assessment server (`AssessServer.kt`).

## Setup

1. Install dependencies:
   ```bash
   pip install -r requirements.txt
   ```

2. Configure environment variables (create a `.env` file or export them):
   ```bash
   export VERIFY_TOKEN="your_whatsapp_verify_token"
   export WHATSAPP_TOKEN="your_meta_whatsapp_access_token"
   export PHONE_NUMBER_ID="your_whatsapp_phone_number_id"
   export ASSESS_URL="http://localhost:8080/assess"
   ```

## Running the Relay Server

Start the FastAPI server with Uvicorn:
```bash
uvicorn relay:app --reload --port 8000
```

Expose it publicly using ngrok (for Meta Webhook configuration):
```bash
ngrok http 8000
```

## Local Testing Mode

You can test the relay locally against your running Android emulator/device without making any Meta API calls:
```bash
python relay.py test path/to/image.jpg "Is this healthy?"
```
