import type { InjectionKey, Ref } from 'vue'
export interface BusinessPeopleContext { names: Ref<Record<number, string>> }
export const businessPeopleKey: InjectionKey<BusinessPeopleContext> = Symbol('businessPeople')
