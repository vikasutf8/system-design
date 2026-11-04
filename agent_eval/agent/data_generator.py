
import random
from datetime import datetime, timedelta

first_names = [
    "John", "Jane", "Alice", "Bob", "Charlie",
    "David", "Emma", "Sophia", "Michael", "Oliver"
]

last_names = [
    "Doe", "Smith", "Johnson", "Brown", "Wilson",
    "Taylor", "Anderson", "Thomas", "Martin"
]

items = [
    "book", "pen", "notebook", "laptop", "phone",
    "headphones", "keyboard", "mouse", "monitor",
    "backpack", "bottle", "watch", "tablet",
    "charger", "diary", "calculator", "speaker"
]

def random_date():
    start_date = datetime(2022, 1, 1)
    end_date = datetime(2026, 10, 31)

    days = (end_date - start_date).days
    purchase_date = start_date + timedelta(
        days=random.randint(0, days)
    )

    return purchase_date.strftime("%Y-%m-%d")


def generate_users(total_users=5):
    users_data = {}

    for i in range(1, total_users + 1):
        first = random.choice(first_names)
        last = random.choice(last_names)

        user = {
            "name": f"{first} {last}",
            "email": f"{first.lower()}.{last.lower()}{i}@example.com"
        }

        selected_items = random.sample(
            items,
            random.randint(2, 5)
        )

        for item in selected_items:
            user[item] = {
                "price": round(random.uniform(2, 2000), 2),
                "date_of_purchase": random_date()
            }

        users_data[f"user{i}"] = user

    return users_data


import pprint

users_data = generate_users(100)

with open("data.py", "w") as file:
    file.write("users_data = ")
    pprint.pprint(users_data, stream=file, sort_dicts=False)

print("Data successfully saved to data.py")
