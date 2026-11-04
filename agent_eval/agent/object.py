from pydantic import BaseModel, Field

# specific format of reply

class Answer(BaseModel):
    answer: str = Field(..., description="The answer to the question")
    conversation: bool = Field(default=False, description="The conversational is end or not")
    reasoning: str = Field(..., description="The reasoning behind the answer")
    thoughts: str = Field(..., description="The thoughts behind the answer")


class PurchaseItem(BaseModel):
    item_name: str = Field(..., description="The name of the item to be purchased")
    quantity: int = Field(..., description="The quantity of the item to be purchased")