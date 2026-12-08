import os
import sys
import threading
import logging
import requests
from fastapi import FastAPI, Request, BackgroundTasks, HTTPException
from fastapi.responses import PlainTextResponse

app = FastAPI()

logger = logging.getLogger("relay")
if not logger.handlers:
    handler = logging.StreamHandler()
    handler.setFormatter(logging.Formatter("%(asctime)s [%(levelname)s] %(name)s: %(message)s"))
    logger.addHandler(handler)
logger.setLevel(logging.INFO)

VERIFY_TOKEN = os.getenv("VERIFY_TOKEN", "")
WHATSAPP_TOKEN = os.getenv("WHATSAPP_TOKEN", "")
PHONE_NUMBER_ID = os.getenv("PHONE_NUMBER_ID", "")
ASSESS_URL = os.getenv("ASSESS_URL", "http://localhost:8080/assess")

processed_message_ids = set()
processed_lock = threading.Lock()
request_lock = threading.Lock()

def call_assess_server(files: dict, data: dict) -> dict:
    try:
        with request_lock:
            resp = requests.post(ASSESS_URL, files=files, data=data, timeout=120)

        if resp.status_code == 429:
            logger.error("Assess server returned 429 Too Many Requests")
            raise RuntimeError("The assessment service is busy, try again in a minute.")
        if resp.status_code == 503:
            logger.error("Assess server returned 503 Service Unavailable")
            raise RuntimeError("The AI model is not loaded on the device yet. Please open the app and load a model.")
        if resp.status_code != 200:
            logger.error(f"Assess server returned status code {resp.status_code}")
            raise RuntimeError(f"Assessment service returned error status {resp.status_code}.")

        return resp.json()
    except requests.exceptions.RequestException as e:
        logger.error(f"Request exception connecting to assess server: {e}")
        raise RuntimeError("I can’t reach the analysis phone right now. Please try again later. This is general guidance, not medical advice.")
    except Exception as e:
        if isinstance(e, RuntimeError):
            raise e
        logger.error(f"Unexpected error calling assess server: {e}")
        raise RuntimeError("I can’t reach the analysis phone right now. Please try again later. This is general guidance, not medical advice.")

def call_describe_server(json_data: dict) -> dict:
    describe_url = ASSESS_URL.replace("/assess", "/describe")
    try:
        with request_lock:
            resp = requests.post(describe_url, json=json_data, timeout=120)

        if resp.status_code == 429:
            logger.error("Describe server returned 429 Too Many Requests")
            raise RuntimeError("The assessment service is busy, try again in a minute.")
        if resp.status_code == 503:
            logger.error("Describe server returned 503 Service Unavailable")
            raise RuntimeError("The AI model is not loaded on the device yet. Please open the app and load a model.")
        if resp.status_code != 200:
            logger.error(f"Describe server returned status code {resp.status_code}")
            raise RuntimeError(f"Assessment service returned error status {resp.status_code}.")

        return resp.json()
    except requests.exceptions.RequestException as e:
        logger.error(f"Request exception connecting to describe server: {e}")
        raise RuntimeError("I can’t reach the analysis phone right now. Please try again later. This is general guidance, not medical advice.")
    except Exception as e:
        if isinstance(e, RuntimeError):
            raise e
        logger.error(f"Unexpected error calling describe server: {e}")
        raise RuntimeError("I can’t reach the analysis phone right now. Please try again later. This is general guidance, not medical advice.")

@app.get("/webhook")
async def verify_webhook(request: Request):
    mode = request.query_params.get("hub.mode")
    token = request.query_params.get("hub.verify_token")
    challenge = request.query_params.get("hub.challenge")

    if mode == "subscribe" and token == VERIFY_TOKEN:
        return PlainTextResponse(challenge)
    raise HTTPException(status_code=403, detail="Verification failed")

@app.post("/webhook")
async def webhook_receiver(request: Request, background_tasks: BackgroundTasks):
    try:
        body = await request.json()
    except Exception:
        return {"status": "ok"}

    background_tasks.add_task(process_webhook_payload, body)
    return {"status": "ok"}

def process_webhook_payload(body: dict):
    try:
        for entry in body.get("entry", []):
            for change in entry.get("changes", []):
                value = change.get("value", {})
                messages = value.get("messages", [])
                for msg in messages:
                    msg_id = msg.get("id")
                    if not msg_id:
                        continue
                    with processed_lock:
                        if msg_id in processed_message_ids:
                            continue
                        processed_message_ids.add(msg_id)

                    sender = msg.get("from", "")
                    msg_type = msg.get("type", "unknown")
                    last4 = sender[-4:] if len(sender) >= 4 else sender
                    logger.info(f"Incoming POST message type: {msg_type}, sender ending in: {last4}")

                    if msg_type == "text":
                        text_body = msg.get("text", {}).get("body", "").strip()
                        text_lower = text_body.lower()
                        if text_lower in {"hi", "hello", "hey", "help", "start"}:
                            reply = "Please send a photo of a meal with an optional question/caption to get nutritional assessment."
                            send_whatsapp_message(sender, reply)
                        else:
                            try:
                                json_data = call_describe_server({"text": text_body})
                                reply = build_reply_from_describe_json(json_data)
                                send_whatsapp_message(sender, reply)
                            except RuntimeError as e:
                                send_whatsapp_message(sender, str(e))
                    elif msg_type == "image":
                        image_info = msg.get("image", {})
                        media_id = image_info.get("id")
                        caption = image_info.get("caption", "")

                        if not media_id:
                            continue

                        reply = handle_image_assessment(media_id, caption)
                        send_whatsapp_message(sender, reply)
    except Exception as e:
        logger.exception(f"Error processing webhook payload: {e}")

def handle_image_assessment(media_id: str, question: str) -> str:
    try:
        # 1. Fetch media URL from Meta Graph API
        url_endpoint = f"https://graph.facebook.com/v23.0/{media_id}"
        headers = {"Authorization": f"Bearer {WHATSAPP_TOKEN}"}

        resp = requests.get(url_endpoint, headers=headers, timeout=30)
        logger.info(f"WhatsApp Graph API GET media info - Status: {resp.status_code}, Body: {resp.text}")
        if resp.status_code != 200:
            return "Could not retrieve image information from WhatsApp. Please try again."

        media_data = resp.json()
        download_url = media_data.get("url")
        if not download_url:
            return "Could not download image from WhatsApp."

        # 2. Download file into memory only (never to disk)
        img_resp = requests.get(download_url, headers=headers, timeout=60)
        if img_resp.status_code != 200:
            logger.error(f"Failed to download image bytes from Meta API, status: {img_resp.status_code}")
            return "Failed to download image content."
        img_bytes = img_resp.content

        # 3. POST as multipart image with question to ASSESS_URL using call_assess_server
        files = {"image": ("image.jpg", img_bytes, "image/jpeg")}
        data = {"question": question} if question else {}

        result = call_assess_server(files, data)
        return build_reply_from_assess_json(result)

    except RuntimeError as e:
        return str(e)
    except Exception as e:
        logger.exception(f"Unexpected error in handle_image_assessment: {e}")
        return "I can’t reach the analysis phone right now. Please try again later. This is general guidance, not medical advice."

def build_reply_from_assess_json(data: dict) -> str:
    needs_description = data.get("needs_description", False)
    if needs_description:
        return "I’m not sure what this food is. Please send a clearer photo or describe the meal in text."

    foods = data.get("foods", [])
    top_food = foods[0] if foods else {}
    label = top_food.get("label", "Unknown").replace("_", " ")
    conf = int(top_food.get("confidence", 0.0) * 100)

    nutrition = data.get("nutrition")
    nutrition_str = ""
    if nutrition and isinstance(nutrition, dict):
        portion_g = nutrition.get("portion_g", 100)
        scale = portion_g / 100.0
        cal = int(nutrition.get("calories", 0) * scale)
        prot = round(nutrition.get("protein", 0.0) * scale, 1)
        carbs = round(nutrition.get("carbs", 0.0) * scale, 1)
        fat = round(nutrition.get("fat", 0.0) * scale, 1)
        nutrition_str = f"Nutrition for typical portion ({portion_g}g): {cal} kcal, {prot}g protein, {carbs}g carbs, {fat}g fat."
    else:
        nutrition_str = "Nutrition data not available for this food."

    reply_text = data.get("reply", "")
    disclaimer = data.get("disclaimer", "This is general guidance, not medical advice.")

    parts = [
        f"Food: {label} ({conf}% sure)",
        nutrition_str,
        reply_text,
        disclaimer
    ]
    return "\n\n".join([p for p in parts if p])

def build_reply_from_describe_json(data: dict) -> str:
    reply_text = data.get("reply", "")
    disclaimer = data.get("disclaimer", "This is general guidance, not medical advice.")
    parts = [reply_text, disclaimer]
    return "\n\n".join([p for p in parts if p])

def send_whatsapp_message(to_number: str, message_body: str):
    if not WHATSAPP_TOKEN or not PHONE_NUMBER_ID:
        logger.warning("WhatsApp credentials not configured. Cannot send message.")
        return
    api_url = f"https://graph.facebook.com/v23.0/{PHONE_NUMBER_ID}/messages"
    headers = {
        "Authorization": f"Bearer {WHATSAPP_TOKEN}",
        "Content-Type": "application/json"
    }
    payload = {
        "messaging_product": "whatsapp",
        "to": to_number,
        "text": {"body": message_body}
    }
    try:
        resp = requests.post(api_url, json=payload, headers=headers, timeout=30)
        logger.info(f"WhatsApp Graph API POST send message - Status: {resp.status_code}, Body: {resp.text}")
    except Exception as e:
        logger.exception(f"Failed to send WhatsApp message: {e}")

def run_local_test(image_path: str, question: str):
    if not os.path.exists(image_path):
        print(f"Error: Image file not found at {image_path}")
        sys.exit(1)

    try:
        with open(image_path, "rb") as f:
            img_bytes = f.read()

        files = {"image": ("image.jpg", img_bytes, "image/jpeg")}
        data = {"question": question} if question else {}

        print(f"Sending request to {ASSESS_URL}...")
        result = call_assess_server(files, data)
        reply = build_reply_from_assess_json(result)
        print("\n--- WhatsApp Reply ---")
        print(reply)
        print("----------------------")
    except RuntimeError as e:
        print(str(e))
        sys.exit(1)
    except Exception as e:
        logger.exception(f"Test failed with unexpected error: {e}")
        print("I can’t reach the analysis phone right now. Please try again later. This is general guidance, not medical advice.")
        sys.exit(1)

def run_local_test_text(text: str):
    try:
        describe_url = ASSESS_URL.replace("/assess", "/describe")
        payload = {"text": text}
        print(f"Sending request to {describe_url}...")
        result = call_describe_server(payload)
        reply = build_reply_from_assess_json(result)
        print("\n--- WhatsApp Reply ---")
        print(reply)
        print("----------------------")
    except RuntimeError as e:
        print(str(e))
        sys.exit(1)
    except Exception as e:
        logger.exception(f"Test failed with unexpected error: {e}")
        print("I can’t reach the analysis phone right now. Please try again later. This is general guidance, not medical advice.")
        sys.exit(1)

if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] == "test":
        img_path = sys.argv[2] if len(sys.argv) > 2 else ""
        q = sys.argv[3] if len(sys.argv) > 3 else ""
        run_local_test(img_path, q)
    elif len(sys.argv) > 1 and sys.argv[1] == "test-text":
        t = sys.argv[2] if len(sys.argv) > 2 else ""
        run_local_test_text(t)
    else:
        import uvicorn
        uvicorn.run("relay:app", host="0.0.0.0", port=8000, reload=True)
