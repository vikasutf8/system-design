from langchain.tools import tool
from data   import users_data
from datetime import datetime, timedelta,date
from dotenv import load_dotenv
import random
import logging 
from object import PurchaseItem



load_dotenv()


@tool  
def get_user_purchase_history(user_email: str):
    """
    Retrieves the purchase history of a user based on their email.

    Args:
        user_email (str): The email of the user.

    Returns:
        dict: A dictionary containing the user's purchase history.
    """
    logging.info(f"Fetching purchase history for user: {user_email}")
    user_data = users_data.get(user_email)
    if not user_data:
        return {"error": "User not found."}

    purchase_history = {}
    for item_name, item_info in user_data.items():
        if isinstance(item_info, dict) and "price" in item_info and "date_of_purchase" in item_info:
            purchase_history[item_name] = {
                "price": item_info["price"],
                "date_of_purchase": item_info["date_of_purchase"]
            }

    return purchase_history

@tool
def calculate_refund_amount(user_email: str, items:list[PurchaseItem]):
    """
    Calculates the total refund amount for a user based on their purchase history and the items they want to refund.

    Args:
        user_email (str): The email of the user.
        items (list[PurchaseItem]): A list of items the user wants to refund.
    Returns:
        float: The total refund amount.
    """
    logging.info(f"Calculating refund amount for user: {user_email}")
    purchase_history = get_user_purchase_history.invoke(user_email)
    if "error" in purchase_history:
        return purchase_history["error"]

    total_refund = 0.0
    for item in items:
        if item.item_name in purchase_history:
            total_refund += purchase_history[item.item_name]["price"] * item.quantity

    return total_refund



@tool
def issue_refund_ticket(refund_amount: float, user_email: str, items:list[PurchaseItem]):
    """
    Issues a refund ticket for a user based on the refund amount and the items they want to refund.

    Args:
        refund_amount (float): The total refund amount.
        user_email (str): The email of the user.
        items (list[PurchaseItem]): A list of items the user wants to refund.   


    Returns:
        dict: A dictionary containing the refund ticket information.
    """ 
    logging.info(f"Issuing refund ticket for user: {user_email} with amount: {refund_amount}")
    refund_ticket = {
        "user_email": user_email,
        "refund_amount": refund_amount,
        "items": [{"name": item.item_name, "quantity": item.quantity} for item in items],
        "ticket_id": f"R-{random.randint(1000, 9999)}",
        "date_issued": datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    }
    return refund_ticket


@tool
def check_current_date():
    """
    Returns the current date in YYYY-MM-DD format.

    Returns:
        str: The current date.
    """
    current_date = date.today().strftime("%Y-%m-%d")
    logging.info(f"Current date is: {current_date}")
    return current_date


if __name__ == "__main__":
    print(get_user_purchase_history.invoke("user17"))

    # {'monitor': {'price': 109.72, 'date_of_purchase': '2025-07-19'}, 'diary': {'price': 1621.12, 'date_of_purchase': '2023-03-12'}, 'headphones': {'price': 1863.25, 'date_of_purchase': '2024-10-08'}, 'mouse': {'price': 651.02, 'date_of_purchase': '2023-02-25'}, 'backpack': {'price': 1418.35, 'date_of_purchase': '2023-03-23'}}


    refund_items = [PurchaseItem(item_name="monitor", quantity=1), PurchaseItem(item_name="diary", quantity=1)]

    print(calculate_refund_amount.invoke({"user_email": "user17", "items": refund_items}))
    # 1729.84

    print(issue_refund_ticket.invoke({"refund_amount": 1729.84, "user_email": "user17", "items": refund_items}))
    # {'user_email': 'user17', 'refund_amount': 1729.84, 'items': [{'name': 'monitor', 'quantity': 1}, {'name': 'diary', 'quantity': 1}], 'ticket_id': 'R-1234', 'date_issued': '2024-06-15 12:34:56'}

    print(check_current_date.invoke({}))