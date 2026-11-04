from models import model
form tool import get_user_purchase_history, calculate_refund_amount
form tool import issue_refund_ticket, check_current_date
from prompts import agent_system_prompt
from objects import PurchaseItem
from langchain.agents import initialize_agent, Tool, AgentType
from uuid import uuid4
form dotenv import load_dotenv

load_dotenv()


agent = initialize_agent(
    model=model,
    sytsem_prompt=agent_system_prompt,
    tools=[
        Tool(
            name="get_user_purchase_history",
            func=get_user_purchase_history,
            description="Retrieves the purchase history of a user based on their email."
        ),
        Tool(           
            name="calculate_refund_amount",
            func=calculate_refund_amount,
            description="Calculates the total refund amount for a user based on their purchase history and the
    items they want to refund." 
        ),
        Tool(
            name="issue_refund_ticket",
            func=issue_refund_ticket,
            description="Issues a refund ticket for a user based on their purchase history and the items they want to refund."
        ),
        Tool(
            name="check_current_date",  
            func=check_current_date,
            description="Checks the current date and time."
        )   

    ],
    response_format=Answer,
    checkpointer =InMemorySaver()
)


#to run need configuration with in-memory checkpointer and response format.

def run_conversation():
    config ={"configurable": {
        "conversation_id"   : str(uuid4()),}}

    question = HumanMessage(content="I want to refund my purchase of 2 items, item A and item B. My email is
    user@example.com.")
    conversation =True

    while conversation:
        response = agent.invoke(question, config=config)
        print(response.content)
        conversation = response.content.conversation
        structured_response = response["structured_response"]
        print("Structured Response:", structured_response.answer)
        if conversation:
            user_input = input("User: ")
            question = HumanMessage(content=user_input)
            